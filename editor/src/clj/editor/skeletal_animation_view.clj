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

(ns editor.skeletal-animation-view
  "Native authoring workspace for skeletons, region/mesh attachments and animation."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as string]
            [dynamo.graph :as g]
            [editor.dialogs :as dialogs]
            [editor.localization :as localization]
            [editor.resource :as resource]
            [editor.skeletal-animation-atlas :as atlas]
            [editor.skeletal-animation-attachments :as attachments]
            [editor.skeletal-animation-audio :as audio]
            [editor.skeletal-animation-auto-rig :as auto-rig]
            [editor.skeletal-animation-constraints :as constraints]
            [editor.skeletal-animation-curve-view :as curve-view]
            [editor.skeletal-animation-data :as data]
            [editor.skeletal-animation-dragonbones :as dragonbones]
            [editor.skeletal-animation-events :as events]
            [editor.skeletal-animation-geometry :as geometry]
            [editor.skeletal-animation-graph-edit :as graph-edit]
            [editor.skeletal-animation-inherit :as inherit]
            [editor.skeletal-animation-io :as animation-io]
            [editor.skeletal-animation-linter :as linter]
            [editor.skeletal-animation-mesh :as mesh]
            [editor.skeletal-animation-mixing :as mixing]
            [editor.skeletal-animation-navigation :as navigation]
            [editor.skeletal-animation-physics :as physics]
            [editor.skeletal-animation-playback :as playback]
            [editor.skeletal-animation-preview-export :as preview-export]
            [editor.skeletal-animation-project :as project]
            [editor.skeletal-animation-properties :as properties]
            [editor.skeletal-animation-psd :as psd]
            [editor.skeletal-animation-render :as render]
            [editor.skeletal-animation-rig-ui :as rig-ui]
            [editor.skeletal-animation-selection :as selection]
            [editor.skeletal-animation-skin :as skin]
            [editor.skeletal-animation-slot-view :as slot-view]
            [editor.skeletal-animation-slots :as slots]
            [editor.skeletal-animation-smart-mesh :as smart-mesh]
            [editor.skeletal-animation-texture-view :as texture-view]
            [editor.skeletal-animation-textures :as textures]
            [editor.skeletal-animation-timeline :as timeline]
            [editor.skeletal-animation-toolbar :as animation-toolbar]
            [editor.skeletal-animation-tools :as tools]
            [editor.skeletal-animation-tools-extra :as tools-extra]
            [editor.skeletal-animation-trace-view :as trace-view]
            [editor.skeletal-animation-workspace-view :as workspace-view]
            [editor.ui :as ui]
            [editor.view :as view]
            [editor.workspace :as workspace]
            [util.coll :as coll])
  (:import [java.io File]
           [javafx.animation AnimationTimer]
           [javafx.beans.binding Bindings]
           [javafx.beans.value ChangeListener]
           [javafx.collections FXCollections ListChangeListener]
           [javafx.embed.swing SwingFXUtils]
           [javafx.geometry Insets Orientation Pos Side]
           [javafx.scene Node Scene]
           [javafx.scene.canvas Canvas GraphicsContext]
           [javafx.scene.control Button ButtonType CheckBox CheckMenuItem ComboBox ContentDisplay ContextMenu CustomMenuItem Dialog Label ListView MenuButton MenuItem SelectionMode ScrollPane ScrollPane$ScrollBarPolicy Separator SeparatorMenuItem Slider SplitPane Tab TabPane TabPane$TabClosingPolicy TextField ToggleButton ToolBar Tooltip TreeItem TreeView]
           [javafx.scene.image Image]
           [javafx.scene.input KeyCode MouseButton MouseEvent ScrollEvent]
           [javafx.scene.layout AnchorPane BorderPane GridPane HBox Priority Region StackPane VBox]
           [javafx.scene.paint Color]
           [javafx.scene.shape Circle SVGPath]
           [javafx.scene.text Font Text]
           [javafx.stage FileChooser FileChooser$ExtensionFilter Stage]
           [javafx.util StringConverter]
           [javax.imageio ImageIO]))

(def ^:private transform-properties data/supported-properties)

(defn- tr [context key]
  ((:localization context) (localization/message (str "skeletal." key))))

(defn- identify! [^Node node id]
  (.setId node (str "skeletal-" id))
  node)

(defn- button [context id label action]
  (doto (identify! (Button. (tr context label)) id)
    (.setFocusTraversable false)
    (.setOnAction (ui/event-handler _ (action)))))

(defn- label [text]
  (Label. (str text)))

(defn- row [nodes]
  (let [box (HBox. 5.0)]
    (.setAlignment box Pos/CENTER_LEFT)
    (.addAll (.getChildren box) ^java.util.Collection nodes)
    box))

(defn- tool-strip [nodes]
  (doto (ToolBar. (into-array Node nodes))
    (.setMinWidth 0.0)))

(defn- column [nodes]
  (let [box (VBox. 6.0)]
    (.addAll (.getChildren box) ^java.util.Collection nodes)
    box))

(defn- set-min-width! [^Region region ^double target]
  (when (> (abs (- (.getMinWidth region) target)) 0.01)
    (.setMinWidth region target)))

(defn- set-min-height! [^Region region ^double target]
  (when (> (abs (- (.getMinHeight region) target)) 0.01)
    (.setMinHeight region target)))

(defn- adaptive-split-pane [^Orientation orientation fit!]
  (doto (proxy [SplitPane] []
          (layoutChildren []
            (fit! this)
            (proxy-super layoutChildren)))
    (.setOrientation orientation)
    (.setMinSize 0.0 0.0)))

(defn- responsive-tool-host [viewport overlay palette]
  (let [host (doto (BorderPane.) (.setId "skeletal-viewport-host") (.setMinSize 120.0 100.0))
        dock (doto (ScrollPane.) (.setId "skeletal-tool-dock")
                   (.setFitToHeight true) (.setFitToWidth false) (.setPannable false)
                   (.setVbarPolicy ScrollPane$ScrollBarPolicy/NEVER)
                   (.setHbarPolicy ScrollPane$ScrollBarPolicy/AS_NEEDED)
                   (.setMinSize 0.0 0.0) (.setMaxHeight javafx.scene.layout.Region/USE_PREF_SIZE))
        compact (atom nil)
        refresh (fn refresh-tool-layout []
                  (let [needed (+ 24.0 (.prefWidth ^javafx.scene.layout.Region overlay -1.0))
                        narrow (or (< (.getWidth host) needed) (< (.getHeight host) 420.0))]
                    (when (not= narrow @compact)
                      (reset! compact narrow)
                      (if narrow
                        (do (.remove (.getChildren ^StackPane viewport) overlay)
                            (.setContent dock overlay) (.setBottom host dock))
                        (do (.setContent dock nil) (.setBottom host nil)
                            (.add (.getChildren ^StackPane viewport) overlay))))
                    (.setPrefHeight dock (+ 22.0 (.prefHeight ^javafx.scene.layout.Region overlay -1.0)))))
        listener (reify ChangeListener (changed [_ _ _ _] (refresh)))]
    (.setCenter host viewport)
    (.setMinWidth ^javafx.scene.layout.Region overlay javafx.scene.layout.Region/USE_PREF_SIZE)
    (.setMaxWidth ^javafx.scene.layout.Region overlay javafx.scene.layout.Region/USE_PREF_SIZE)
    (.setMaxHeight ^javafx.scene.layout.Region palette javafx.scene.layout.Region/USE_PREF_SIZE)
    (.addListener (.widthProperty host) listener)
    (.addListener (.heightProperty host) listener)
    (.addListener (.layoutBoundsProperty ^Node overlay) listener)
    (ui/user-data! host ::refresh-tool-layout refresh)
    host))

(defn- authoring-icon [kind]
  (let [path (get {:bone "M3,2 L6,3 L12,9 L13,12 L10,13 L4,7 Z M3,2 L2,5 L4,7 M10,13 L13,12"
                   :slot "M8,2 A6,6 0 1 0 8,14 A6,6 0 1 0 8,2 M8,5 A3,3 0 1 0 8,11 A3,3 0 1 0 8,5"
                   :region "M2,3 L14,3 L14,13 L2,13 Z M3,11 L7,6 L10,10 L12,8 L14,11"
                   :linkedmesh "M2,3 L12,3 L12,13 L2,13 Z M2,3 L12,13 M12,3 L2,13 M10,1 L15,1 L15,6"
                   :point "M8,1 L8,15 M1,8 L15,8 M8,4 A4,4 0 1 0 8,12 A4,4 0 1 0 8,4"
                   :boundingbox "M2,3 L12,1 L15,12 L5,15 Z"
                   :clipping "M1,4 L11,1 L15,10 L6,15 Z M1,4 L15,10"
                   :ik "M2,13 L7,5 L13,9 M4,1 L9,1 L9,6 M11,11 L15,11 L15,15 L11,15 Z"
                   :event "M3,2 L13,2 L13,12 L8,12 L5,15 L5,12 L3,12 Z"
                   :mesh "M2,3 L13,2 L14,13 L3,14 Z M2,3 L8,8 L13,2 M3,14 L8,8 L14,13 M2,3 L3,14 M8,8 L14,13"
                   :move "M8,1 L8,15 M1,8 L15,8 M5,4 L8,1 L11,4 M5,12 L8,15 L11,12 M4,5 L1,8 L4,11 M12,5 L15,8 L12,11"
                   :rotate "M13,5 A6,6 0 1 0 14,10 M13,1 L13,5 L9,5"
                   :scale "M2,10 L2,14 L6,14 M2,14 L14,2 M10,2 L14,2 L14,6"
                   :shear "M5,3 L14,3 L11,13 L2,13 Z"
                   :weights "M3,4 L8,1 L13,4 L13,12 L8,15 L3,12 Z M3,4 L13,12 M13,4 L3,12"
                   :path "M1,13 C3,1 12,15 15,2 M1,11 L3,11 L3,13 L1,13 Z M13,2 L15,2 L15,4 L13,4 Z"
                   :pose "M8,1 L8,3 M3,5 L13,5 M8,4 L8,10 M8,10 L3,15 M8,10 L13,15"
                   :create "M8,2 L8,14 M2,8 L14,8"
                   :local "M3,4 L8,1 L13,4 L13,12 L8,15 L3,12 Z M3,4 L8,8 L13,4 M8,8 L8,15"
                   :parent "M3,2 L7,2 L7,6 L3,6 Z M5,6 L5,11 L10,11 M10,9 L14,9 L14,13 L10,13 Z"
                   :world "M8,1 A7,7 0 1 0 8,15 A7,7 0 1 0 8,1 M1,8 L15,8 M8,1 C3,5 3,11 8,15 C13,11 13,5 8,1"
                   :key "M8,2 L14,8 L8,14 L2,8 Z"
                   :animation "M4,2 L13,8 L4,14 Z"
                   :view "M1,8 Q8,-1 15,8 Q8,17 1,8 M10,8 A2,2 0 1 0 6,8 A2,2 0 1 0 10,8"
                   :texture "M2,2 L14,2 L14,14 L2,14 Z M3,11 L6,7 L9,10 L11,6 L13,11 M4,4 L6,4"
                   :root "M2,3 L6,3 L8,5 L14,5 L14,13 L2,13 Z"}
                  kind "M3,3 L13,3 L13,13 L3,13 Z")]
    (doto (SVGPath.)
      (.setContent path)
      (.setMouseTransparent true)
      (ui/add-style! "skeletal-icon")
      (ui/add-style! (str "skeletal-icon-" (name kind))))))

(defn- settings-menu-item [content width]
  (ui/add-style! content "skeletal-settings-content")
  (let [scroll (doto (ScrollPane. content)
                 (.setFitToWidth true)
                 (.setHbarPolicy ScrollPane$ScrollBarPolicy/NEVER)
                 (.setPrefWidth width)
                 (.setPrefViewportHeight 420.0)
                 (.setMaxHeight 460.0))]
    (ui/add-style! scroll "skeletal-settings-scroll")
    (doto (CustomMenuItem. scroll false)
      (-> .getStyleClass (.add "skeletal-settings-item")))))

(defn- choice [id values selected action]
  (let [box (identify! (ComboBox. (FXCollections/observableArrayList ^java.util.Collection (vec values))) id)]
    (properties/fit-choice-text! box)
    (.setValue box selected)
    (.setOnAction box (ui/event-handler _ (action (.getValue box))))
    box))

(defn- number-field [id value action]
  (let [field (doto (identify! (TextField. (format "%.3f" (double value))) id)
                (ui/add-style! "inspector-number-field"))
        last-text (atom (.getText field))
        gesture (atom nil)
        commit (fn commit-number []
                 (try
                   (let [n (tools/numeric-value (.getText field) (Double/parseDouble @last-text))]
                     (if (Double/isFinite n)
                       (do (.setStyle field "")
                           (when (not= @last-text (.getText field))
                             (action n)
                             (.setText field (format "%.3f" n))
                             (reset! last-text (.getText field))))
                       (.setStyle field "-fx-border-color: #d85b62;")))
                   (catch NumberFormatException _
                     (.setStyle field "-fx-border-color: #d85b62;"))))]
    (ui/user-data! field ::last-number-text last-text)
    (.setPrefColumnCount field 6)
    (.setOnAction field (ui/event-handler _ (commit)))
    (let [cancel (fn cancel-number-drag []
                   (when-let [drag @gesture]
                     (when (:active drag)
                       (when-let [f (:cancel (ui/user-data field ::number-preview))] (f))
                       (.setText field (:text drag)))
                     (reset! gesture nil)))]
      (.addEventFilter field MouseEvent/MOUSE_PRESSED
        (ui/event-handler event
          (when (= MouseButton/PRIMARY (.getButton ^MouseEvent event))
            (try
              (reset! gesture {:start-y (.getSceneY ^MouseEvent event) :last-y (.getSceneY ^MouseEvent event)
                               :value (tools/numeric-value (.getText field) (Double/parseDouble @last-text))
                               :text (.getText field) :active false})
              (catch NumberFormatException _ (reset! gesture nil))))))
      (.addEventFilter field MouseEvent/MOUSE_DRAGGED
        (ui/event-handler event
          (when-let [drag @gesture]
            (let [y (.getSceneY ^MouseEvent event)
                  active (or (:active drag) (> (abs (- y (:start-y drag))) 3.0))]
              (when active
                (when-not (:active drag)
                  (when-let [f (:begin (ui/user-data field ::number-preview))] (f)))
                (let [drag (if (:active drag) drag
                               (assoc drag :text (.getText field)
                                      :value (tools/numeric-value (.getText field) (Double/parseDouble @last-text))))
                      step (if (.isShiftDown ^MouseEvent event) 0.1 1.0)
                      value (+ (:value drag) (* step (- (:last-y drag) y)))]
                  (when (Double/isFinite value)
                    (reset! gesture (assoc drag :last-y y :active true :value value))
                    (.setText field (format "%.3f" value))
                    (when-let [f (:preview (ui/user-data field ::number-preview))] (f value))))
                (.consume ^MouseEvent event))))))
      (.addEventFilter field MouseEvent/MOUSE_RELEASED
        (ui/event-handler event
          (when (:active @gesture)
            (if-let [f (:finish (ui/user-data field ::number-preview))]
              (do (f) (reset! last-text (.getText field)))
              (commit))
            (reset! gesture nil)
            (when-let [^Node target (ui/user-data field ::number-focus-target)]
              (.requestFocus target))
            (.consume ^MouseEvent event))
          (reset! gesture nil)))
      (.addEventFilter field javafx.scene.input.KeyEvent/KEY_PRESSED
        (ui/event-handler event
          (when (and (:active @gesture) (= KeyCode/ESCAPE (.getCode ^javafx.scene.input.KeyEvent event)))
            (cancel) (.consume ^javafx.scene.input.KeyEvent event))))
      (ui/user-data! field ::cancel-number-drag cancel))
    (.setOnScroll field
                  (ui/event-handler event
                    (when (= field (some-> field .getScene .getFocusOwner))
                      (try
                        (let [step (if (.isShiftDown ^ScrollEvent event) 0.1 1.0)
                              value (tools/numeric-value (.getText field) (Double/parseDouble @last-text))]
                          (.setText field (str (+ value (* step (Math/signum (.getDeltaY ^ScrollEvent event))))))
                          (commit))
                        (catch NumberFormatException _ (.setStyle field "-fx-border-color: #d85b62;")))
                      (.consume ^ScrollEvent event))))
    (.addListener (.focusedProperty field)
                  (reify ChangeListener
                    (changed [_ _ before after]
                      (when (and before (not after))
                        (if (:active @gesture)
                          ((ui/user-data field ::cancel-number-drag))
                          (commit))))))
    field))

(defn- refresh-number-field! [^TextField field value]
  (let [text (str value)]
    (.setText field text)
    (reset! (ui/user-data field ::last-number-text) text)))

(defn- text-field [id value action]
  (doto (identify! (TextField. (str value)) id)
    (.setOnAction (ui/event-handler event (action (.getText ^TextField (.getSource event)))))))

(defn- message! [context text]
  (.setText ^Label (:status context) (str text)))

(defn- attempt! [context f]
  (try
    (let [result (f)]
      (message! context "")
      result)
    (catch Exception e
      (message! context (.getMessage e))
      nil)))

(defn- resource-node-at [context evaluation-context]
  (let [basis (:basis evaluation-context)
        view-node (:view-node @(:state context))
        node (if view-node
               (when (g/node-exists? basis view-node)
                 (g/node-value view-node :resource-node evaluation-context))
               (:resource-node context))]
    (when (and node (g/node-exists? basis node)) node)))

(defn- current-resource-node [context]
  (g/with-auto-evaluation-context evaluation-context
    (resource-node-at context evaluation-context)))

(defn- baseline-document [context]
  ;; Read from one graph basis: resource sync can replace nodes.
  (g/with-auto-evaluation-context evaluation-context
    (if-let [node (resource-node-at context evaluation-context)]
      (g/node-value node :document evaluation-context)
      (throw (ex-info "Skeletal resource reloaded or unavailable."
                      {:type ::resource-unavailable})))))

(defn- document [context]
  (or (:draft @(:state context))
      (let [baseline (baseline-document context)]
        (or (tools/pending-document @(:state context) baseline) baseline))))

(defn- synchronize-resource! [context]
  (when-let [node (current-resource-node context)]
    (let [state @(:state context)
          previous (:bound-resource-node state (:resource-node context))]
      (when (not= previous node)
        ;; Never replay a gesture captured against a deleted resource onto its
        ;; replacement. Retain interrupted edits for recovery, outside undo.
        (swap! (:state context)
               (fn rebind-resource [state]
                 (cond-> (-> state
                             (dissoc :draft :drag :pending-pose :discarded-pose :pose-undo :pose-redo
                                     :draw-token :timeline-token :inspector-token)
                             (assoc :bound-resource-node node :playing false))
                   (or (:draft state) (:pending-pose state))
                   (assoc :interrupted-resource-edit
                     (select-keys state [:draft :drag :pending-pose :discarded-pose :pose-undo :pose-redo])))))
        (when-let [canvas (:canvas context)]
          (when-let [pending (ui/user-data canvas ::drag-input)]
            (reset! pending nil)))))
    node))

(defn- install-resource-guard! [context]
  ;; Intercept at the parent before the workspace's specific shortcut filters.
  (let [^Node root (:root context)
        ^Node host (or (.getParent root) root)
        guard (ui/event-handler event
                (when-not (synchronize-resource! context)
                  (.consume ^javafx.event.Event event)))]
    (.addEventFilter host javafx.scene.input.InputEvent/ANY guard)
    (.addEventFilter host javafx.event.ActionEvent/ANY guard)))

(defn- require-editable-preview! [context]
  (let [state @(:state context)]
    (when (and (= "animate" (:mode state)) (or (:mixer-enabled state) (:mix-enabled state) (:mix-transition state)))
      (throw (ex-info (tr context "mix-readonly") {})))))

(defn- commit! [context doc]
  (when-not (= doc (baseline-document context))
    (require-editable-preview! context)
    (data/validate-document doc)
    (g/transact (concat (g/operation-label (localization/message "skeletal.edit"))
                        (when-let [sequence (:operation-sequence context)] (g/operation-sequence sequence))
                        (g/set-property (current-resource-node context) :document doc))))
  (swap! (:state context) dissoc :draft :pending-pose :pose-undo :pose-redo :discarded-pose))

(defn- entity [entities id]
  (coll/first-where #(= id (:id %)) entities))

(defn- unique-id [entities prefix]
  (let [ids (into #{} (map :id) entities)]
    (loop [i 1]
      (let [id (str prefix i)]
        (if (contains? ids id) (recur (inc i)) id)))))

(defn- animation [context doc]
  (or (entity (:animations doc) (:animation @(:state context))) (first (:animations doc))))

(defn- selected-bone [context doc]
  (let [{:keys [selected-kind selected]} @(:state context)]
    (case selected-kind
      :bone (entity (:bones doc) selected)
      :slot (entity (:bones doc) (:bone (entity (:slots doc) selected)))
      :ik (entity (:bones doc) (:target (entity (:ik doc) selected)))
      :transform (entity (:bones doc) (:target (entity (:transform doc) selected)))
      :path (entity (:bones doc) (first (:bones (entity (:path doc) selected))))
      :physics (entity (:bones doc) (:bone (entity (:physics doc) selected)))
      nil)))

(declare sampled-slots)

(defn- selected-slot [context doc]
  (when (= :slot (:selected-kind @(:state context)))
    (entity (:slots (if (= "animate" (:mode @(:state context))) (sampled-slots context doc) doc))
            (:selected @(:state context)))))

(defn- mixed-preview [context doc]
  (let [state @(:state context)]
    (when (and (= "animate" (:mode state)) (:mixer-enabled state)
               (= doc (get-in state [:mixer-state :document])))
      (:mixer-sample state))))

(defn- preview-value [context kind source key produce]
  (if-let [cache (:preview-cache context)]
    (if-let [entry (coll/first-where #(and (identical? source (:source %)) (= key (:key %))) (get @cache kind))]
      (:value entry)
      (let [value (produce)]
        ;; Keep only the current draft and its gesture baseline per category.
        (swap! cache update kind #(coll/into-> % [{:source source :key key :value value}] (take 1)))
        value))
    (produce)))

(defn- sampled-slots [context doc]
  (or (:sampled-slots context)
      (mixed-preview context doc)
      (let [state @(:state context)
            animation-id (when (= "animate" (:mode state)) (:id (animation context doc)))
            time (if animation-id (:time state) 0.0)]
        (preview-value context :slots doc [animation-id time]
                       (fn sample-preview-slots [] (slots/sample-slots doc animation-id time))))))

(defn- editable-preview-attachment [context doc]
  (or (not= "animate" (:mode @(:state context)))
      (:preview-deform-editable (entity (:slots (sampled-slots context doc)) (:selected @(:state context))))))

(defn- require-current-inspector! [context doc]
  (when-let [selection (:inspector-selection context)]
    (when-not (= selection (select-keys @(:state context) [:mode :animation :selected-kind :selected]))
      (throw (ex-info "The inspector selection has changed." {}))))
  (when-let [key (:attachment-edit-key context)]
    (when-not (= key (:preview-attachment-key (selected-slot context doc)))
      (throw (ex-info (tr context "preview-attachment-readonly") {})))))

(defn- change! [context f]
  (attempt! context
            #(let [_ (when (and (:setup-only context) (not= "setup" (:mode @(:state context))))
                       (throw (ex-info (tr context "setup-edit-only") {})))
                   doc (baseline-document context)]
               (require-current-inspector! context doc)
               ;; A field can lose focus after playback switches the attachment.
               ;; Recheck at commit time, including controls from the previous inspector.
               (when-let [slot-id (:attachment-edit-slot context)]
                 (when-not (and (= :slot (:selected-kind @(:state context)))
                                (= slot-id (:selected @(:state context)))
                                (editable-preview-attachment context doc))
                   (throw (ex-info (tr context "preview-attachment-readonly") {}))))
               (let [pending (tools/pending-document @(:state context) doc)
                     changed (f doc)]
                 (commit! context changed)
                 (when (and (:preserve-pending context) pending (not= pending changed))
                   (swap! (:state context) tools/stage-pose changed pending))
                 changed))))

(defn- setup-change! [context f]
  (change! (assoc context :setup-only true) f))

(defn- commit-pose! [context doc]
  (if (and (= "animate" (:mode @(:state context))) (false? (:auto-key @(:state context))))
    (do
      (data/validate-document doc)
      (swap! (:state context) tools/stage-pose (baseline-document context) doc))
    (commit! context doc)))

(defn- pose-change! [context f]
  (attempt! context #(let [doc (document context)]
                       (require-current-inspector! context doc)
                       (require-editable-preview! context)
                       (when (and (:attachment-edit-slot context) (not (editable-preview-attachment context doc)))
                         (throw (ex-info (tr context "preview-attachment-readonly") {})))
                       (commit-pose! context (f doc)))))

(defn- animation-key-change! [context f]
  (attempt! context
            (fn commit-animation-key []
              (require-current-inspector! context (document context))
              (require-editable-preview! context)
              (when-not (= "animate" (:mode @(:state context)))
                (throw (ex-info "Animation keys require animation mode." {})))
              (commit! context (f (document context))))))

(defn- evaluated-pose [context doc]
  (let [{:keys [mode time]} @(:state context)
        animation-id (when (= "animate" mode) (:id (animation context doc)))
        time (if animation-id time 0.0)]
    (or (:evaluated-pose context)
        (:pose (mixed-preview context doc))
        (preview-value context :pose doc [animation-id time]
                       (fn evaluate-preview-pose []
                         (if-let [cache (:pose-cache context)]
                           (let [evaluated (data/evaluate-pose-with-slots-state doc animation-id time @cache slots/sample-slots)]
                             (reset! cache (:state evaluated))
                             (:pose evaluated))
                           (data/evaluate-pose-with-slots doc animation-id time slots/sample-slots)))))))

(defn- pose [context doc]
  (:bones (evaluated-pose context doc)))

(defn- point [[a b c d tx ty] [x y]]
  [(+ (* a x) (* c y) tx) (+ (* b x) (* d y) ty)])

(defn- inverse-point [[a b c d tx ty] [x y]]
  (let [det (- (* a d) (* b c))]
    (when (> (Math/abs (double det)) 1.0e-10)
      (let [x (- x tx) y (- y ty)]
        [(/ (- (* d x) (* c y)) det) (/ (- (* a y) (* b x)) det)]))))

(defn- screen [context [x y]]
  (let [{:keys [zoom pan-x pan-y]} @(:state context)]
    [(+ pan-x (* zoom x)) (- pan-y (* zoom y))]))

(defn- world [context x y]
  (let [{:keys [zoom pan-x pan-y]} @(:state context)]
    [(/ (- x pan-x) zoom) (/ (- pan-y y) zoom)]))

(defn- attachment-points [context doc slot transforms]
  (let [attachment (:attachment slot)
        matrix (get transforms (:bone slot) [1.0 0.0 0.0 1.0 0.0 0.0])]
    (cond
      (or (nil? attachment) (not (#{"region" "mesh" "path" "boundingbox" "clipping" "point"} (get attachment :type "region")))) []
      (#{"mesh" "path" "boundingbox" "clipping"} (:type attachment))
      (let [deform (when (= "animate" (:mode @(:state context)))
                     (get (if (contains? context :sampled-deforms)
                            (:sampled-deforms context)
                            (:deforms (sampled-slots context doc)))
                          (:id slot)))]
        (preview-value context :mesh-points attachment [matrix transforms deform]
                       (fn mesh-world-points []
                         (geometry/mesh-world-vertices attachment matrix transforms deform))))
      (= "point" (:type attachment))
      (coll/into-> (:points (geometry/attachment-world-geometry attachment transforms (:bone slot) nil)) [] cat)
      :else
      (let [r (Math/toRadians (double (get attachment :rotation 0)))
            a (* (Math/cos r) (double (get attachment :scale-x 1)))
            b (* (Math/sin r) (double (get attachment :scale-x 1)))
            c (* (- (Math/sin r)) (double (get attachment :scale-y 1)))
            d (* (Math/cos r) (double (get attachment :scale-y 1)))
            local [a b c d (get attachment :x 0) (get attachment :y 0)]
            w (/ (double (:width attachment)) 2.0)
            h (/ (double (:height attachment)) 2.0)]
        (into [] cat (mapv #(point matrix (point local %)) [[(- w) h] [w h] [w (- h)] [(- w) (- h)]]))))))

(defn- image! [context path]
  (when-not (string/blank? path)
    (let [root (.getCanonicalFile (io/file (:project-root context)))
          file (.getCanonicalFile (io/file root (string/replace path #"^/" "")))]
      (when (.startsWith (.toPath file) (.toPath root))
        (let [factor (double (get context :texture-scale 1.0))
              key [(.getPath file) (.lastModified file) (.length file) factor]]
          (if (contains? @(:images context) key)
            (get @(:images context) key)
            (let [image (when (.isFile file)
                          (if (= 1.0 factor)
                            (Image. (str (.toURI file)) false)
                            (try
                              (when-let [source (ImageIO/read file)]
                                (SwingFXUtils/toFXImage (textures/resize-image source factor) nil))
                              (catch java.io.IOException _ nil))))
                  image (when (and image (not (.isError image))) image)]
              (swap! (:images context) (fn replace-cached-image [images]
                                         (assoc (coll/into-> images {} (remove (fn [[old-key _]] (= (first old-key) (first key))))) key image)))
              image)))))))

(defn- hidden-bone-ids [doc hidden]
  (if-not (pos? (count hidden))
    #{}
    (let [parents (coll/into-> (:bones doc) {} (map (juxt :id :parent)))]
      (coll/into-> (:bones doc) #{}
        (filter (fn bone-hidden? [{:keys [id]}]
                  (loop [current id]
                    (cond
                      (nil? current) false
                      (contains? hidden current) true
                      :else (recur (get parents current))))))
        (map :id)))))

(defn- render-slots [context doc sampled evaluated]
  (let [context (assoc context :sampled-slots sampled :sampled-deforms (:deforms sampled))
        transforms (:transforms evaluated)
        state (when-let [s (:state context)] @s)
        hidden-bones (hidden-bone-ids doc (:hidden-bones state))
        hidden-slots (or (:hidden-slots state) #{})
        active-bones (get evaluated :active-bone-ids (set (mapv :id (:bones evaluated))))]
    (mapv (fn [slot]
            (let [attachment (:attachment slot)
                  type (get attachment :type "region")
                  topology (when (#{"region" "mesh"} type)
                             (preview-value context :render-topology attachment nil
                                            (fn render-topology []
                                              {:uvs (vec (partitionv 2 (if (= "mesh" type) (:uvs attachment) [0.0 0.0 1.0 0.0 1.0 1.0 0.0 1.0])))
                                               :triangles (vec (partitionv 3 (if (= "mesh" type) (:triangles attachment) [0 1 2 0 2 3])))})))]
              (cond
                (or (not (contains? active-bones (:bone slot)))
                    (contains? hidden-bones (:bone slot))
                    (contains? hidden-slots (:id slot))
                    (nil? attachment))
                {:id (:id slot) :marker true}

                (= "clipping" type)
                (let [geometry (geometry/attachment-world-geometry attachment transforms (:bone slot) (get (:deforms sampled) (:id slot)))]
                  {:id (:id slot) :clip-polygon (mapv #(screen context %) (:points geometry)) :clip-end (:end geometry)})

                (#{"region" "mesh"} type)
                {:id (:id slot)
                 :points (mapv #(screen context %) (partitionv 2 (attachment-points context doc slot transforms)))
                 :uvs (:uvs topology)
                 :triangles (:triangles topology)
                 :image (image! (assoc context :texture-scale (textures/scale doc)) (:path attachment))
                 :tint (mapv * (subvec (get attachment :color [1.0 1.0 1.0 1.0]) 0 3)
                             (subvec (get slot :color [1.0 1.0 1.0 1.0]) 0 3))
                 :dark-tint (get slot :dark-color [0.0 0.0 0.0])
                 :blend (get slot :blend "normal")
                 :opacity (* (double (get (:color attachment) 3 1)) (double (get (:color slot) 3 1)))}

                :else {:id (:id slot) :marker true}))) (:slots sampled))))

(defn- ghost-pass-scaled [rendered pass tint opacity-scale]
  (let [prefix [:ghost pass]
        terminal [prefix :end]
        positions (coll/into-> (range (count rendered)) {} (map (fn [index] [(:id (nth rendered index)) index])))]
    (conj (mapv (fn [index slot]
                  (let [end-position (get positions (:clip-end slot))
                        end (if (and end-position (> end-position index)
                                     (not (:clip-polygon (nth rendered end-position))))
                              [prefix (:clip-end slot)] terminal)]
                    (cond-> (assoc slot :id [prefix (:id slot)])
                      (:clip-polygon slot) (assoc :clip-end end)
                      (:points slot) (assoc :tint tint :dark-tint [0.0 0.0 0.0]
                                            :opacity (* (double opacity-scale) (:opacity slot 1.0))))))
                (range (count rendered)) rendered)
          {:id terminal :marker true})))

(defn- ghost-slots [context doc]
  (let [{:keys [ghosting playing mode animation time fps
                ghost-before ghost-after ghost-step ghost-opacity
                ghost-while-playing ghost-selected-only
                ghost-before-color ghost-after-color selected-bones selected-slots]
         :or {ghost-before 1 ghost-after 1 ghost-step 3.0 ghost-opacity 0.22
              ghost-while-playing false ghost-selected-only false
              ghost-before-color [0.4 0.7 1.0] ghost-after-color [1.0 0.5 0.3]}
         :as state} @(:state context)
        duration (:duration (entity (:animations doc) animation))]
    (when (and ghosting (or (not playing) ghost-while-playing) (= "animate" mode) duration)
      (let [selected-filter (when ghost-selected-only
                              (let [bone-set (set selected-bones)
                                    slot-set (set selected-slots)]
                                (coll/into-> (:slots doc) #{}
                                  (filter #(or (contains? slot-set (:id %))
                                               (contains? bone-set (:bone %))))
                                  (map :id))))
            token [doc animation time fps ghost-before ghost-after ghost-step ghost-opacity
                   ghost-before-color ghost-after-color selected-filter
                   (select-keys state [:zoom :pan-x :pan-y])]
            cache (:ghost-cache context)]
        (if (= token (:token @cache))
          (:slots @cache)
          (let [before-passes (mapv (fn [idx]
                                      [[:before idx] (- (* (double idx) (double ghost-step)))
                                       ghost-before-color (/ (double ghost-opacity) (double idx))])
                                    (range 1 (inc (max 0 (long ghost-before)))))
                after-passes (mapv (fn [idx]
                                     [[:after idx] (* (double idx) (double ghost-step))
                                      ghost-after-color (/ (double ghost-opacity) (double idx))])
                                   (range 1 (inc (max 0 (long ghost-after)))))
                passes (into before-passes after-passes)
                slots (coll/into-> passes []
                        (mapcat (fn [[pass offset tint opacity-scale]]
                                  (let [sample-time (max 0.0 (min duration (+ time (/ offset fps))))
                                        sampled (slots/sample-slots doc animation sample-time)
                                        evaluated (data/evaluate-pose-with-slots doc animation sample-time slots/sample-slots)
                                        context (assoc context :state (atom (assoc state :time sample-time)))
                                        rendered (render-slots context doc sampled evaluated)
                                        rendered (if (coll/not-empty selected-filter)
                                                   (filterv #(or (:clip-polygon %) (contains? selected-filter (:id %))) rendered)
                                                   rendered)]
                                    (ghost-pass-scaled rendered pass tint opacity-scale)))))]
            (reset! cache {:token token :slots slots})
            slots))))))

(defn- resolved-peer-animations [doc state]
  (let [explicit (get state :peer-animations {})
        sync-enabled (boolean (:sync-peer-animations state))
        override (string/trim (str (or (:peer-animation-override state) "")))
        active-anim (:animation state)]
    (if-not (and (= "animate" (:mode state))
                 (or sync-enabled (pos? (count explicit)) (not (string/blank? override))))
      {}
      (reduce (fn [acc {:keys [name document]}]
                (if (= name (:name doc))
                  acc
                  (let [anim-ids (mapv :id (:animations document))
                        anim-set (set anim-ids)
                        chosen (or (get explicit name)
                                   (when (and (not (string/blank? override)) (contains? anim-set override)) override)
                                   (when (and sync-enabled active-anim (contains? anim-set active-anim)) active-anim)
                                   (when sync-enabled (first anim-ids)))]
                    (if chosen (assoc acc name chosen) acc))))
              {} (project/documents doc)))))

(defn- workspace-preview [context doc]
  (let [state @(:state context)
        peer-animations (resolved-peer-animations doc state)
        camera (assoc (select-keys state [:zoom :pan-x :pan-y])
                 :enabled (true? (:show-workspace-peers state))
                 :width (.getWidth ^Canvas (:canvas context))
                 :height (.getHeight ^Canvas (:canvas context))
                 :time (if (= "animate" (:mode state)) (:time state 0.0) 0.0)
                 :peer-animations peer-animations)
        token [doc camera]
        cache (:workspace-cache context)]
    (if (= token (:token @cache))
      (:preview @cache)
      (let [preview (workspace-view/preview doc (:name doc) camera
                                            (fn render-peer [document sampled evaluated camera]
                                              (render-slots (assoc context :state (atom (assoc camera :mode "setup" :time (:time camera 0.0))))
                                                            document sampled evaluated)))]
        (reset! cache {:token token :preview preview})
        preview))))

(defn- mesh-manipulator [context doc]
  (let [state @(:state context)
        slot (selected-slot context doc)]
    (when (and (= "mesh" (get-in slot [:attachment :type]))
               (editable-preview-attachment context doc)
               (#{"move" "rotate" "scale" "shear"} (:tool state)))
      (let [transforms (:transforms (evaluated-pose context doc))
            deforms (when (= "animate" (:mode state))
                      (if (contains? context :sampled-deforms)
                        (:sampled-deforms context)
                        (:deforms (sampled-slots context doc))))]
        (preview-value context :mesh-manipulator doc
                       [slot transforms (get deforms (:id slot)) (select-keys state [:vertices :selected :mode :animation :time :tool :coordinate-space :mesh-pivot])]
                       (fn mesh-frame []
                         (let [points (vec (partitionv 2 (attachment-points context doc slot transforms)))
                               selection (or (coll/not-empty (:vertices state)) (set (range (count points))))
                               center-indices (if (coll/not-empty (:vertices state)) selection
                                                  (let [triangles (get-in slot [:attachment :triangles])]
                                                    (preview-value context :mesh-boundary triangles nil
                                                                   (fn mesh-boundary []
                                                                     (let [edges (coll/into-> (partitionv 3 triangles) []
                                                                                   (mapcat (fn [[a b c]] [(vec (sort [a b])) (vec (sort [b c])) (vec (sort [c a]))])))]
                                                                       (coll/into-> (frequencies edges) #{} (comp (filter #(= 1 (val %))) (mapcat key))))))))
                               center-indices (or (coll/not-empty center-indices) selection)
                               center (mapv #(/ % (count center-indices)) (reduce (fn [sum index] (mapv + sum (points index))) [0.0 0.0] center-indices))
                               token [(:selected state) (:preview-attachment-key slot) (:mode state) (:animation state) (:time state) selection]
                               bone (entity (:bones doc) (:bone slot))]
                           {:points points :selection selection :center center :token token
                            :pivot (if (= token (get-in state [:mesh-pivot :token])) (get-in state [:mesh-pivot :point]) center)
                            :axes (tools/axes bone transforms (:coordinate-space state "parent") (:tool state))})))))))

(defn- mesh-transform-matrix [frame tool start target axis snap]
  (let [[px py] (:pivot frame)
        [[ax ay] [bx by]] (:axes frame)
        basis [ax ay bx by px py]
        inverse (geometry/inverse-transform basis)
        [sx sy] (point inverse start)
        [tx ty] (point inverse target)
        transform (case tool
                    "move" [1.0 0.0 0.0 1.0 (if (= axis 1) 0.0 (- tx sx)) (if (= axis 0) 0.0 (- ty sy))]
                    "rotate" (let [angle (- (Math/atan2 ty tx) (Math/atan2 sy sx))
                                   angle (if snap (Math/toRadians (* 15.0 (Math/round (/ (Math/toDegrees angle) 15.0)))) angle)
                                   c (Math/cos angle) s (Math/sin angle)]
                               [c s (- s) c 0.0 0.0])
                    "scale" (let [ratio (/ (Math/hypot tx ty) (max 1.0e-8 (Math/hypot sx sy)))]
                              [(case axis 0 (if (> (abs sx) 1.0e-8) (/ tx sx) 1.0) 1 1.0 ratio)
                               0.0 0.0 (case axis 1 (if (> (abs sy) 1.0e-8) (/ ty sy) 1.0) 0 1.0 ratio) 0.0 0.0])
                    "shear" (if (= axis 0)
                              [1.0 (/ (- ty sy) (max 1.0 (abs sx))) 0.0 1.0 0.0 0.0]
                              [1.0 0.0 (/ (- tx sx) (max 1.0 (abs sy))) 1.0 0.0 0.0]))]
    (geometry/compose-transforms basis (geometry/compose-transforms transform inverse))))

(defn- rig-links [context doc]
  (preview-value context :rig-links doc nil
                 (fn collect-rig-links []
                   (into (mapv #(assoc (select-keys % [:id :bones]) :kind :ik :controls [(:target %)]) (:ik doc))
                         (mapv (fn [constraint]
                                 (let [slot (entity (:slots doc) (:target constraint))
                                       attachment (:attachment slot)
                                       controls (if (pos? (count (:weights attachment)))
                                                  (coll/into-> (:weights attachment) #{}
                                                    cat (filter #(pos? (:weight %))) (map :bone))
                                                  (if slot #{(:bone slot)} #{}))]
                                   (assoc (select-keys constraint [:id :bones :target]) :kind :path
                                          :controls (rig-ui/ordered-controls doc (:id constraint) controls)))) (:path doc))))))

(defn- control-at [context doc transforms x y]
  (when-not (false? (:show-bones @(:state context)))
    (first (first
             (sort-by second
                      (coll/into-> (rig-links context doc) []
                        (mapcat :controls) (distinct)
                        (filter (get (evaluated-pose context doc) :active-bone-ids (set (mapv :id (:bones doc)))))
                        (keep (fn [id]
                                (when-let [matrix (get transforms id)]
                                  (let [[ax ay] (screen context (point matrix [0.0 0.0]))
                                        distance (Math/hypot (- x ax) (- y ay))]
                                    (when (< distance 12.0)
                                      [id [distance (if (= id (:selected @(:state context))) 0 1) id]])))))))))))

(defn- bone-at [context doc bones transforms x y]
  ;; Visible controller handles win over ordinary shafts inside their fixed
  ;; screen-space radius, even when the shaft is geometrically closer.
  (or (control-at context doc transforms x y)
      (first (first (sort-by second
                             (coll/into-> bones []
                               (keep (fn [bone]
                                       (let [[ax ay] (screen context (point (get transforms (:id bone)) [0.0 0.0]))
                                             [bx by] (screen context (point (get transforms (:id bone)) [(:length bone) 0.0]))
                                             dx (- bx ax) dy (- by ay) size (+ (* dx dx) (* dy dy))
                                             t (if (< size 1.0e-8) 0.0 (max 0.0 (min 1.0 (/ (+ (* (- x ax) dx) (* (- y ay) dy)) size))))
                                             distance (Math/hypot (- x (+ ax (* t dx))) (- y (+ ay (* t dy))))]
                                         (when (< distance 8.0)
                                           [(:id bone) [distance (Math/hypot (- x ax) (- y ay)) (if (= (:id bone) (:selected @(:state context))) 0 1)]]))))))))))

(defn- weight-color [bone]
  (Color/hsb (double (mod (hash bone) 360)) 0.65 0.95))

(defn- draw-bone! [^GraphicsContext gc [x y] [ex ey] active hovered tint]
  (let [dx (- ex x) dy (- ey y) length (Math/hypot dx dy)
        color (or tint (Color/web (cond active "#78e8ed" hovered "#efffff" :else "#aeb7b9")))
        radius (if active 4.5 3.5)]
    (.setLineWidth gc 1.25)
    (when (> length 5.0)
      (let [ux (/ dx length) uy (/ dy length)
            half-width (min (if active 7.0 5.5) (max 3.0 (* length 0.16)))
            shoulder (min (* length 0.28) 15.0)
            bx (+ x (* ux shoulder)) by (+ y (* uy shoulder))
            xs (double-array [x (- bx (* uy half-width)) ex (+ bx (* uy half-width))])
            ys (double-array [y (+ by (* ux half-width)) ey (- by (* ux half-width))])]
        (.setFill gc (if (or active hovered tint) color (Color/web "#929b9dcc")))
        (.setStroke gc (Color/web "#303638"))
        (.fillPolygon gc xs ys 4)
        (.strokePolygon gc xs ys 4)
        (when (or active hovered)
          (.setStroke gc color)
          (.strokePolygon gc xs ys 4))))
    ;; A screen-sized origin remains readable for short and zero-length bones.
    (.setFill gc (Color/web "#353c3e"))
    (.fillOval gc (- x radius) (- y radius) (* 2.0 radius) (* 2.0 radius))
    (.setStroke gc color)
    (.setLineWidth gc (if active 1.75 1.25))
    (.strokeOval gc (- x radius) (- y radius) (* 2.0 radius) (* 2.0 radius))
    (when (<= length 5.0)
      (.strokeLine gc (- x radius 3.0) y (- x radius) y)
      (.strokeLine gc (+ x radius) y (+ x radius 3.0) y)
      (.strokeLine gc x (- y radius 3.0) x (- y radius))
      (.strokeLine gc x (+ y radius) x (+ y radius 3.0)))
    (.setFill gc color)))

(defn- draw-weight-overlay! [^GraphicsContext gc state points triangles weights]
  (when (and (:weight-overlay state) (pos? (count weights)))
    (let [colors (mapv (fn [influences]
                         (reduce (fn [rgb {:keys [bone weight]}]
                                   (let [^Color color (if (and (:weight-selected-only state) (not (contains? (or (coll/not-empty (:weight-bones state)) #{(:weight-bone state)}) bone)))
                                                        Color/BLACK (weight-color bone))]
                                     (mapv + rgb (mapv #(* weight %) [(.getRed color) (.getGreen color) (.getBlue color)]))))
                                 [0.0 0.0 0.0] influences)) weights)]
      (doseq [[a b c] triangles
              i (range 4) j (range (- 4 i))
              bary (cond-> [[[i j] [(inc i) j] [i (inc j)]]]
                     (< (+ i j) 3) (conj [[(inc i) j] [(inc i) (inc j)] [i (inc j)]]))]
        (let [coordinates (mapv (fn [[u v]] (mapv #(+ (* (- 1.0 (/ (+ u v) 4.0)) %1) (* (/ u 4.0) %2) (* (/ v 4.0) %3))
                                                  (points a) (points b) (points c))) bary)
              [u v] (mapv #(/ % 12.0) (reduce #(mapv + %1 %2) [0.0 0.0] bary))
              rgb (mapv #(+ (* (- 1.0 u v) %1) (* u %2) (* v %3)) (colors a) (colors b) (colors c))]
          (.setFill gc (Color/color (min 1.0 (rgb 0)) (min 1.0 (rgb 1)) (min 1.0 (rgb 2)) 0.65))
          (.fillPolygon gc (double-array (mapv first coordinates)) (double-array (mapv second coordinates)) 3))))))

(def ^:private transform-handle-length 76.0)

(defn- bone-rotation-handle [context doc]
  (let [state @(:state context)]
    (when (and (= "rotate" (:tool state)) (= :bone (:selected-kind state))
               (not (:playing state)))
      (when-let [bone (selected-bone context doc)]
        (let [matrix (get (:transforms (evaluated-pose context doc)) (:id bone))]
          {:center (screen context (point matrix [0.0 0.0])) :radius 48.0})))))

(defn- rotation-handle-hit? [handle x y]
  (when-let [{[px py] :center radius :radius} handle]
    (<= (abs (- (Math/hypot (- x px) (- y py)) radius)) 10.0)))

(defn- build-lattice-entry [context doc slot cols rows]
  (let [transforms (:transforms (evaluated-pose context doc))
        world-verts (vec (attachment-points context doc slot transforms))]
    (when (>= (count world-verts) 6)
      {:slot-id (:id slot)
       :cols cols
       :rows rows
       :mode (:mode @(:state context))
       :lattice (tools-extra/make-lattice world-verts cols rows)})))

(defn- active-lattice [context doc]
  (let [state @(:state context)
        slot (selected-slot context doc)]
    (when (and (:lattice-enabled state)
               (= :slot (:selected-kind state))
               slot
               (= "mesh" (get-in slot [:attachment :type]))
               (editable-preview-attachment context doc))
      (let [cols (long (max 1 (min 6 (:lattice-cols state 2))))
            rows (long (max 1 (min 6 (:lattice-rows state 2))))
            existing (:lattice state)]
        (if (and existing
                 (= (:id slot) (:slot-id existing))
                 (= cols (:cols existing))
                 (= rows (:rows existing))
                 (= (:mode state) (:mode existing)))
          existing
          (when-let [entry (build-lattice-entry context doc slot cols rows)]
            (swap! (:state context) assoc :lattice entry)
            entry))))))

(defn- hit-lattice-handle [context doc x y]
  (when-let [entry (active-lattice context doc)]
    (let [{:keys [cols rows control-points]} (:lattice entry)
          stride (inc cols)]
      (reduce-kv
        (fn [_ idx pt]
          (let [[sx sy] (screen context pt)]
            (when (< (Math/hypot (- (double x) (double sx)) (- (double y) (double sy))) 10.0)
              (reduced {:col (mod idx stride) :row (quot idx stride) :entry entry}))))
        nil control-points))))

(defn- draw-lattice-overlay! [context ^GraphicsContext gc doc]
  (when-let [{:keys [lattice]} (active-lattice context doc)]
    (let [{:keys [cols rows control-points]} lattice
          stride (inc cols)
          pts (mapv #(screen context %) control-points)]
      (.setStroke gc (Color/web "#f4b36c"))
      (.setLineWidth gc 1.5)
      (.beginPath gc)
      (doseq [r (range (inc rows))
              c (range cols)
              :let [[x0 y0] (nth pts (+ (* r stride) c))
                    [x1 y1] (nth pts (+ (* r stride) (inc c)))]]
        (.moveTo gc x0 y0) (.lineTo gc x1 y1))
      (doseq [c (range (inc cols))
              r (range rows)
              :let [[x0 y0] (nth pts (+ (* r stride) c))
                    [x1 y1] (nth pts (+ (* (inc r) stride) c))]]
        (.moveTo gc x0 y0) (.lineTo gc x1 y1))
      (.stroke gc)
      (doseq [[sx sy] pts]
        (.setFill gc (Color/web "#f4b36c"))
        (.fillOval gc (- sx 5.0) (- sy 5.0) 10.0 10.0)
        (.setStroke gc (Color/web "#171717"))
        (.setLineWidth gc 1.2)
        (.strokeOval gc (- sx 5.0) (- sy 5.0) 10.0 10.0)))))

(defn- pinned-skin-overlays [context doc]
  (let [state @(:state context)
        raw (str (or (:pinned-skins state) ""))
        pinned (coll/into-> (string/split raw #",") []
                 (map string/trim)
                 (remove string/blank?))
        available (set (data/skin-names doc))
        active (get doc :active-skin "default")
        valid (filterv #(and (contains? available %) (not= % active)) (distinct pinned))]
    (if (coll/empty? valid)
      {:slots [] :labels []}
      (let [anim-id (when (= "animate" (:mode state)) (:id (animation context doc)))
            time (if (= "animate" (:mode state)) (:time state 0.0) 0.0)
            spacing (max 180.0 (* 260.0 (double (:zoom state 1.0))))]
        (reduce-kv
          (fn [acc idx skin-name]
            (let [skin-doc (data/select-skin doc skin-name)
                  dx (* (inc idx) spacing)
                  offset-ctx (assoc context :state (atom (update state :pan-x + dx)))
                  sampled (slots/sample-slots skin-doc anim-id time)
                  evaluated (data/evaluate-pose-with-slots skin-doc anim-id time slots/sample-slots)
                  rendered (mapv (fn [slot]
                                   (cond-> (assoc slot :id [:pinned-skin skin-name (:id slot)])
                                     (:clip-end slot) (assoc :clip-end [:pinned-skin skin-name (:clip-end slot)])))
                                 (render-slots offset-ctx skin-doc sampled evaluated))
                  label-x (+ (double (:pan-x state 300.0)) dx -48.0)
                  label-y (- (double (:pan-y state 300.0)) 140.0)]
              (-> acc
                  (update :slots into rendered)
                  (update :labels conj {:name (str "Skin: " skin-name) :x label-x :y label-y}))))
          {:slots [] :labels []}
          valid)))))

(defn- draw! [context]
  (let [doc (document context)
        state @(:state context)
        sampled (sampled-slots context doc)
        context (assoc context :sampled-slots sampled :sampled-deforms (:deforms sampled))
        context (assoc context :evaluated-pose (evaluated-pose context doc))
        ^Canvas canvas (:canvas context)
        ^GraphicsContext gc (.getGraphicsContext2D canvas)
        ^Canvas background (:background context)
        ^GraphicsContext grid (.getGraphicsContext2D background)
        width (.getWidth canvas) height (.getHeight canvas)
        bones (pose context doc)
        transforms (:transforms (evaluated-pose context doc))
        selected (:selected state)
        control-ids (coll/into-> (rig-links context doc) #{} (mapcat :controls))
        highlighted-bones (cond-> (conj (into (:selected-bones state #{}) (get-in state [:binding :bones]))
                                        (:id (selected-bone context doc)))
                            (= "weights" (:tool state)) (conj (:weight-bone state)))
        active-bones (get (evaluated-pose context doc) :active-bone-ids (set (mapv :id bones)))
        render-slots (render-slots context doc sampled (evaluated-pose context doc))
        pinned-skins (pinned-skin-overlays context doc)
        peers (workspace-preview context doc)
        hovered-bone (when (and (:pointer state) (not (:drag state)))
                       (let [[x y] (:pointer state)] (bone-at context doc bones transforms x y)))]
    (swap! (:state context) assoc :preview-warnings (:warnings sampled))
    (.setTransform gc 1.0 0.0 0.0 1.0 0.0 0.0)
    (.clearRect gc 0.0 0.0 width height)
    (.setFill grid (Color/web "#606063")) (.fillRect grid 0.0 0.0 width height)
    (.setFill grid (Color/web "#666669"))
    (doseq [x (range 0.0 width 96.0)
            y (range 0.0 height 96.0)
            :when (even? (+ (long (/ x 96.0)) (long (/ y 96.0))))]
      (.fillRect grid x y 96.0 96.0))
    (.setStroke grid (Color/web "#414144")) (.setLineWidth grid 1.0)
    (.strokeLine grid (:pan-x state) 0.0 (:pan-x state) height)
    (.strokeLine grid 0.0 (:pan-y state) width (:pan-y state))
    (when-let [reference (image! context (:reference-image state))]
      (.setGlobalAlpha grid (double (:reference-opacity state 0.35)))
      (.drawImage grid reference (- (:pan-x state) (* (:zoom state) (/ (.getWidth reference) 2.0)))
                  (- (:pan-y state) (* (:zoom state) (/ (.getHeight reference) 2.0)))
                  (* (:zoom state) (.getWidth reference)) (* (:zoom state) (.getHeight reference)))
      (.setGlobalAlpha grid 1.0))
    ((:render! (:renderer context)) width height
     (if (false? (:show-images state))
       []
       (into (into (into (:slots peers) (:slots pinned-skins)) (ghost-slots context doc)) render-slots)))
    (when (not (false? (:show-bones state)))
      (.setStroke gc (Color/web "#a3a3a8"))
      (.setLineWidth gc 1.0)
      (doseq [{[x y] :from [tx ty] :to opacity :opacity} (:bone-lines peers)]
        (.setGlobalAlpha gc opacity)
        (draw-bone! gc [x y] [tx ty] false false nil))
      (.setGlobalAlpha gc 1.0))
    (.setFont gc (Font/font 12.0))
    (doseq [{:keys [name active] [x y width height] :bounds} (:labels peers)]
      (.setFill gc (Color/web (if active "#3e5065" "#39393c")))
      (.fillRoundRect gc x y width height 6.0 6.0)
      (.setFill gc (Color/web (if active "#e1e5e9" "#a5a5aa")))
      (.fillText gc name (+ x 8.0) (+ y 16.0) (- width 96.0)))
    (doseq [{:keys [name x y]} (:labels pinned-skins)]
      (.setFill gc (Color/web "#3e5065cc"))
      (.fillRoundRect gc (double x) (double y) 128.0 22.0 6.0 6.0)
      (.setFill gc (Color/web "#e1e5e9"))
      (.fillText gc ^String name (+ (double x) 8.0) (+ (double y) 15.0) 112.0))
    (doseq [slot (:slots sampled)
            :let [shape (when (contains? active-bones (:bone slot))
                          (geometry/attachment-world-geometry (:attachment slot) transforms (:bone slot) (get (:deforms sampled) (:id slot))))]
            :when shape]
      (let [points (mapv #(screen context %) (:points shape))
            xs (double-array (mapv first points)) ys (double-array (mapv second points))]
        (.setStroke gc (Color/web (case (:type shape) "clipping" "#6da3d6" "boundingbox" "#65c98b" "#e9ab58")))
        (.setLineWidth gc (if (= selected (:id slot)) 2.0 1.0))
        (if (= "point" (:type shape))
          (when (= 2 (count points))
            (let [[[x y] [tx ty]] points] (.strokeOval gc (- x 4.0) (- y 4.0) 8.0 8.0) (.strokeLine gc x y tx ty)))
          (.strokePolygon gc xs ys (count points)))
        (when (and (= :slot (:selected-kind state)) (= selected (:id slot)) (= "path" (:tool state)))
          (doseq [[index [x y]] (map-indexed vector points)]
            (.setFill gc (if (contains? (:vertices state) index) Color/ORANGE (Color/web "#73cae5")))
            (.fillOval gc (- x 3.5) (- y 3.5) 7.0 7.0)))))
    (doseq [{:keys [id points triangles] :as rendered-slot} (render/render-plan render-slots)
            :let [mesh-selected (and (= :slot (:selected-kind state))
                                     (contains? (:selected-slots state #{selected}) id)
                                     (= "mesh" (get-in (entity (:slots sampled) id) [:attachment :type])))
                  editing-mesh (and (= id selected) (#{"move" "rotate" "scale" "shear" "mesh" "weights"} (:tool state)))]
            :when (and points (or (= id (:hover-slot state))
                                  (and (= :slot (:selected-kind state)) (contains? (:selected-slots state #{selected}) id)
                                       (editable-preview-attachment context doc))))]
      (when (and editing-mesh (= "weights" (:tool state)))
        (draw-weight-overlay! gc state points triangles (get-in (selected-slot context doc) [:attachment :weights])))
      (when mesh-selected
        (let [{:keys [boundary interior]} (preview-value context :wireframe triangles nil (fn mesh-wireframe [] (selection/wireframe-edges triangles)))]
          (.setLineWidth gc 1.0)
          (doseq [[edges color] [[interior "#85eceb55"] [boundary "#85eceb"]]]
            (.setStroke gc (Color/web color))
            (.beginPath gc)
            (doseq [[a b] edges]
              (let [[ax ay] (points a) [bx by] (points b)]
                (.moveTo gc ax ay) (.lineTo gc bx by)))
            (.stroke gc))))
      (when (and mesh-selected editing-mesh)
        (let [edges (get-in (selected-slot context doc) [:attachment :constrained-edges])]
          (.setLineWidth gc 1.5)
          (doseq [[a b :as edge] edges]
            (let [[ax ay] (points a) [bx by] (points b)]
              (.setStroke gc (if (= (set edge) (set (:mesh-edge state))) Color/WHITE (Color/web "#e9ab58")))
              (.strokeLine gc ax ay bx by))))
        (when-let [[a b] (:mesh-edge state)]
          (when (and (< a (count points)) (< b (count points)))
            (let [[ax ay] (points a) [bx by] (points b)]
              (.setStroke gc Color/WHITE) (.setLineWidth gc 2.0)
              (.strokeLine gc ax ay bx by)))))
      (when mesh-selected
        (doseq [[index [x y]] (map-indexed vector points)]
          (.setFill gc (if (and editing-mesh (contains? (:vertices state #{(:vertex state)}) index)) Color/WHITE (Color/web "#85eceb")))
          (.fillOval gc (- x 3.5) (- y 3.5) 7.0 7.0)
          (when (and editing-mesh (= index (:hover-vertex state)))
            (.setStroke gc (Color/web "#85eceb")) (.strokeOval gc (- x 6) (- y 6) 12 12))
          (when (and editing-mesh (= "weights" (:tool state)) (not= false (:weight-pies state))
                     (or (not (:weight-selected-only state)) (contains? (:vertices state) index)
                         (coll/any? #(and (contains? (or (coll/not-empty (:weight-bones state)) #{(:weight-bone state)}) (:bone %)) (pos? (:weight %)))
                                    (get-in (selected-slot context doc) [:attachment :weights index]))))
            (let [influences (get-in (selected-slot context doc) [:attachment :weights index])
                  radius (if (contains? (:vertices state) index) 7.0 4.5)]
              (reduce (fn [angle influence]
                        (let [extent (* 360.0 (:weight influence))]
                          (.setFill gc (weight-color (:bone influence)))
                          (.fillArc gc (- x radius) (- y radius) (* 2 radius) (* 2 radius) angle extent javafx.scene.shape.ArcType/ROUND)
                          (+ angle extent))) 0.0 influences)))))
      (when (pos? (count points))
        (let [xs (mapv first points) ys (mapv second points)
              left (reduce min xs) top (reduce min ys)]
          (.setStroke gc (Color/web (if (= id (:hover-slot state)) "#d1ffff" "#85eceb")))
          (.setLineWidth gc 1.0)
          (let [source (select-keys rendered-slot [:image :uvs :triangles])
                cache (get @(:selection-outlines context) id)
                binding (if (= source (:source cache)) (:binding cache) (selection/bind-outline rendered-slot))
                segments (if (and (= source (:source cache)) (= points (:points cache)))
                           (:segments cache)
                           (selection/project-outline binding points))
                right (reduce max xs) bottom (reduce max ys)]
            (when (not (identical? segments (:segments cache)))
              (swap! (:selection-outlines context) assoc id {:source source :binding binding :points points :segments segments}))
            (.setLineCap gc javafx.scene.shape.StrokeLineCap/ROUND)
            (.beginPath gc)
            (doseq [[[x0 y0] [x1 y1]] segments]
              (.moveTo gc x0 y0) (.lineTo gc x1 y1))
            (.stroke gc)
            (.setLineCap gc javafx.scene.shape.StrokeLineCap/BUTT)
            (.strokeRect gc left top (- right left) (- bottom top))
            (.setLineWidth gc 2.0)
            (doseq [[x y dx dy] [[left top 1 1] [right top -1 1] [left bottom 1 -1] [right bottom -1 -1]]]
              (.strokeLine gc x y (+ x (* dx 9.0)) y)
              (.strokeLine gc x y x (+ y (* dy 9.0)))))))
      (when (and mesh-selected (= id selected))
        (draw-lattice-overlay! context gc doc)))
    (doseq [slot (:slots sampled) :when (= "path" (get-in slot [:attachment :type]))]
      (let [attachment (:attachment slot)
            curves (constraints/path-curves attachment (get transforms (:bone slot)) transforms (get (:sampled-deforms context) (:id slot)))
            active (and (= :slot (:selected-kind state)) (= selected (:id slot)) (editable-preview-attachment context doc))]
        (.setStroke gc (Color/web (if active "#f4b36c" "#a1774e")))
        (.setLineWidth gc (if active 2.0 1.0))
        (doseq [curve curves]
          (let [[[x y] [cx1 cy1] [cx2 cy2] [ex ey]] (mapv #(screen context %) curve)]
            (.beginPath gc) (.moveTo gc x y) (.bezierCurveTo gc cx1 cy1 cx2 cy2 ex ey) (.stroke gc)))
        (when active
          (doseq [[index xy] (map-indexed vector (partitionv 2 (attachment-points context doc slot transforms)))]
            (let [[x y] (screen context xy)]
              (.setFill gc (if (contains? (:vertices state) index) Color/ORANGE (Color/web "#73cae5")))
              (.fillOval gc (- x 4.0) (- y 4.0) 8.0 8.0))))))
    (when-let [{:keys [start current]} (or (:selection-box state) (:bone-selection-box state) (:slot-selection-box state))]
      (let [[x0 y0] start [x1 y1] current]
        (.setFill gc (Color/web "#4b9fe122"))
        (.fillRect gc (min x0 x1) (min y0 y1) (abs (- x1 x0)) (abs (- y1 y0)))
        (.setStroke gc (Color/web "#73cae5"))
        (.strokeRect gc (min x0 x1) (min y0 y1) (abs (- x1 x0)) (abs (- y1 y0)))))
    (when (and (= "weights" (:tool state)) (not= "direct" (:brush-mode state)) (:pointer state))
      (let [[x y] (:pointer state) radius (double (:brush-radius state 40.0))]
        (.setStroke gc (Color/web "#d9d9d9"))
        (.setLineWidth gc 1.0)
        (.strokeOval gc (- x radius) (- y radius) (* radius 2) (* radius 2))))
    (when (= "weights" (:tool state))
      (when-let [bound-bones (coll/not-empty (mesh/binding-bones (:attachment (selected-slot context doc))))]
        (let [shown (vec (take 10 bound-bones))
              box-w 160.0
              row-h 16.0
              box-h (+ 24.0 (* row-h (count shown)))
              box-x (max 8.0 (- width box-w 10.0))
              box-y 10.0]
          (.setFill gc (Color/rgb 28 30 33 0.86))
          (.fillRoundRect gc box-x box-y box-w box-h 6.0 6.0)
          (.setStroke gc (Color/web "#555c63"))
          (.setLineWidth gc 1.0)
          (.strokeRoundRect gc box-x box-y box-w box-h 6.0 6.0)
          (.setFont gc (Font/font 11.0))
          (.setFill gc (Color/web "#dfe4e8"))
          (.fillText gc (tr context "weights-legend") (+ box-x 8.0) (+ box-y 15.0) (- box-w 16.0))
          (doseq [[idx bone-id] (map-indexed vector shown)
                  :let [ry (+ box-y 22.0 (* idx row-h))
                        active? (= bone-id (:weight-bone state))]]
            (when active?
              (.setFill gc (Color/rgb 95 160 190 0.25))
              (.fillRect gc (+ box-x 3.0) (- ry 2.0) (- box-w 6.0) row-h))
            (.setFill gc ^Color (weight-color bone-id))
            (.fillRect gc (+ box-x 8.0) (+ ry 1.0) 10.0 10.0)
            (.setFill gc (Color/web (if active? "#ffffff" "#cfd6dc")))
            (.fillText gc (str bone-id) (+ box-x 24.0) (+ ry 10.0) (- box-w 30.0))))))
    (let [hidden-bones (hidden-bone-ids doc (:hidden-bones state))]
      (when (not (false? (:show-bones state)))
        (doseq [bone (sort-by #(contains? highlighted-bones (:id %)) bones)
                :when (and (contains? active-bones (:id bone)) (not (contains? hidden-bones (:id bone))))
                :let [matrix (get transforms (:id bone))
                      origin (screen context (point matrix [0.0 0.0]))
                      [ex ey :as tip] (screen context (point matrix [(double (:length bone)) 0.0]))
                      active (contains? highlighted-bones (:id bone))
                      hovered (= hovered-bone (:id bone))]]
          (draw-bone! gc origin tip active hovered
                      (when (and (= "weights" (:tool state))
                                 (coll/any? #{(:id bone)} (mesh/binding-bones (:attachment (selected-slot context doc)))))
                        (weight-color (:id bone))))
          (when (and (not (contains? control-ids (:id bone))) (or active hovered (:show-names state)))
            (.setFont gc (Font/font 11.0))
            (.fillText gc (:id bone) (+ ex 8.0) (- ey 5.0)))))
      (when-not (false? (:show-bones state))
        (doseq [[id kind] (coll/into-> (rig-links context doc) {}
                            (mapcat (fn [{:keys [kind controls]}] (mapv #(vector % kind) controls))))
                :when (and (contains? active-bones id) (not (contains? hidden-bones id)))
                :let [[x y] (screen context (point (get transforms id) [0.0 0.0]))
                      active (or (= selected id) (= hovered-bone id))
                      color (Color/web (if (= kind :ik) "#ffcc70" "#78e8ed"))]]
          (.setFill gc (Color/web "#35383a"))
          (.setStroke gc color)
          (.setLineWidth gc (if active 2.5 1.5))
          (.fillOval gc (- x 10.0) (- y 10.0) 20.0 20.0)
          (.strokeOval gc (- x 10.0) (- y 10.0) 20.0 20.0)
          (.strokeLine gc (- x 4.0) y (+ x 4.0) y)
          (.strokeLine gc x (- y 4.0) x (+ y 4.0))
          (.setFill gc color)
          (.setFont gc (Font/font 11.0))
          (let [text (str (tr context (if (= kind :ik) "rig-ik-controller" "rig-path-controller")) " · " id)
                text-width (preview-value context [:control-label id] id text
                                          (fn measure-controller-label []
                                            (.getWidth (.getLayoutBounds (doto (Text. text) (.setFont (Font/font 11.0)))))))
                label-x (max 4.0 (min (+ x 14.0) (- width text-width 4.0)))]
            (.fillText gc text label-x (max 12.0 (- y 14.0)) (max 1.0 (- width 8.0)))))))
    (when (and (not (:playing state)) (#{"move" "scale" "shear"} (:tool state)))
      (when-let [selected (selected-bone context doc)]
        (let [bone (entity bones (:id selected))
              matrix (get transforms (:id bone))
              [x y] (screen context (or (:pivot (mesh-manipulator context doc)) (point matrix [0.0 0.0])))
              axes (tools/axes bone transforms (:coordinate-space state "parent") (:tool state))]
          (doseq [[index [dx dy]] (map-indexed vector axes)]
            (let [ex (+ x (* transform-handle-length dx)) ey (- y (* transform-handle-length dy))]
              (.setStroke gc (Color/web "#242424"))
              (.setLineWidth gc 5.0)
              (.strokeLine gc x y ex ey)
              (.setStroke gc (Color/web (if (zero? index) "#ff3028" "#8cff25")))
              (.setFill gc (Color/web (if (zero? index) "#ff3028" "#8cff25")))
              (.setLineWidth gc 3.0)
              (.strokeLine gc x y ex ey)
              (if (= "move" (:tool state))
                (let [bx (- ex (* 17.0 dx)) by (+ ey (* 17.0 dy))
                      xs (double-array [ex (+ bx (* 8.0 dy)) (- bx (* 8.0 dy))])
                      ys (double-array [ey (+ by (* 8.0 dx)) (- by (* 8.0 dx))])]
                  (.fillPolygon gc xs ys 3)
                  (.setStroke gc (Color/web "#303030"))
                  (.setLineWidth gc 1.0)
                  (.strokePolygon gc xs ys 3))
                (.fillRect gc (- ex 5.0) (- ey 5.0) 10.0 10.0))
              (.setFont gc (Font/font 13.0))
              (.fillText gc (if (zero? index) "X" "Y") (+ ex 8.0) (- ey 8.0)))))))
    (when-let [{[x y] :center radius :radius :as handle} (bone-rotation-handle context doc)]
      (let [[px py] (:pointer state [0.0 0.0])
            active (or (get-in state [:drag :rotation-handle]) (rotation-handle-hit? handle px py))]
        ;; Screen-space dimensions keep tiny bones usable at any zoom.
        (.setStroke gc (Color/web "#242424"))
        (.setLineWidth gc 5.0)
        (.strokeOval gc (- x radius) (- y radius) (* 2.0 radius) (* 2.0 radius))
        (.setStroke gc (Color/web (if active "#ffb18f" "#ee6e59")))
        (.setFill gc (Color/web (if active "#ffb18f" "#ee6e59")))
        (.setLineWidth gc (if active 3.0 2.0))
        (.strokeOval gc (- x radius) (- y radius) (* 2.0 radius) (* 2.0 radius))
        (doseq [direction [-1.0 1.0]]
          (let [ax (+ x (* direction radius))]
            (.fillPolygon gc (double-array [ax (- ax 6.0) (+ ax 6.0)])
                          (double-array [(+ y (* direction 10.0)) (- y (* direction 4.0)) (- y (* direction 4.0))]) 3)))
        (.strokeLine gc (- x 5.0) y (+ x 5.0) y)
        (.strokeLine gc x (- y 5.0) x (+ y 5.0))))
    (when-let [frame (mesh-manipulator context doc)]
      (let [[x y] (screen context (:pivot frame))]
        (.setStroke gc (Color/web "#d7eeee"))
        (.setLineWidth gc 1.5)
        (.strokeLine gc (- x 6.0) y (+ x 6.0) y)
        (.strokeLine gc x (- y 6.0) x (+ y 6.0))
        (when (#{"rotate" "scale"} (:tool state))
          (.strokeOval gc (- x 8.0) (- y 8.0) 16.0 16.0))
        (when (= "rotate" (:tool state))
          (.setStroke gc (Color/web "#ee6e59"))
          (.strokeOval gc (- x 38.0) (- y 38.0) 76.0 76.0))))
    ;; Reuse bindings when switching selections; cap retained image geometry.
    (when (> (count @(:selection-outlines context)) 32)
      (swap! (:selection-outlines context) select-keys (:selected-slots state #{selected})))
    (swap! (:state context) assoc :world-transforms transforms)))

(defn- interpolation-at [keys time fallback]
  (if-let [key (coll/first-where #(== time (:time %)) keys)]
    (if (= "bezier" (:interpolation key)) {:type "bezier" :curve (:curve key)} (:interpolation key))
    fallback))

(defn- change-bone-value [context doc bone-id property value]
  (let [{:keys [mode time interpolation]} @(:state context)]
    (if (= "animate" mode)
      (let [clip (animation context doc)
            track (coll/first-where #(and (= bone-id (:bone %)) (= property (:property %))) (:tracks clip))]
        (data/set-keyframe doc (:id clip) bone-id property time value (interpolation-at (:keys track) time interpolation)))
      (data/update-bone doc bone-id {(keyword property) value}))))

(defn- displayed-bone [context doc bone]
  (let [evaluated (evaluated-pose context doc)
        sampled (entity (:bones evaluated) (:id bone))]
    (when sampled
      (try (tools/displayed-transform sampled (:transforms evaluated) (:coordinate-space @(:state context) "parent"))
           (catch clojure.lang.ExceptionInfo _ sampled)))))

(defn- compensate-edit [context before after]
  (if-not (or (:compensate-bones @(:state context))
              (and (:compensate-images @(:state context)) (= "setup" (:mode @(:state context)))))
    after
    (let [state @(:state context)
          old-bones (pose context before)
          old-world (data/world-transforms old-bones)
          new-bones (pose context after)
          changed (coll/into-> new-bones #{} (keep (fn [bone] (when (not= bone (entity old-bones (:id bone))) (:id bone)))))
          corrected (if (:compensate-bones state)
                      (reduce (fn [result bone]
                                (if (and (contains? changed (:parent bone)) (not (contains? changed (:id bone))))
                                  (let [world (data/world-transforms (pose context result))
                                        fixed (constraints/compensate-bone bone (get old-world (:id bone)) (get world (:parent bone)))]
                                    (reduce (fn [d property] (change-bone-value context d (:id bone) (name property) (get fixed property)))
                                            result [:x :y :rotation :scale-x :scale-y :shear-x :shear-y]))
                                  result)) after new-bones)
                      after)]
      (if (and (:compensate-images state) (= "setup" (:mode state)))
        (let [world (data/world-transforms (:bones corrected))]
          (reduce (fn [result slot]
                    (let [attachment (:attachment slot)
                          old (get old-world (:bone slot))
                          new (get world (:bone slot))]
                      (if (or (nil? attachment) (= old new))
                        result
                        (let [inverse (or (geometry/inverse-transform new) (throw (ex-info "Cannot compensate a collapsed image transform" {})))
                              points (attachment-points context before slot old-world)
                              local (coll/into-> (partitionv 2 points) [] (mapcat #(geometry/transform-point inverse %)))
                              updated (if (= "region" (:type attachment "region"))
                                        (geometry/compensate-region attachment old new)
                                        (if (:weights attachment)
                                          (update attachment :weights
                                                  (fn [weights] (mapv (fn [influences]
                                                                        (mapv (fn [influence]
                                                                                (let [id (:bone influence)
                                                                                      xy (geometry/transform-point (get old-world id) [(:x influence) (:y influence)])
                                                                                      xy (geometry/inverse-transform-point (get world id) xy)]
                                                                                  (when-not xy (throw (ex-info "Cannot compensate collapsed weighted bone" {})))
                                                                                  (assoc influence :x (first xy) :y (second xy)))) influences)) weights)))
                                          (assoc attachment :vertices local)))]
                          (data/update-slot result (:id slot) {:attachment updated}))))) corrected (:slots before)))
        corrected))))

(defn- transform-selection [context doc primary]
  (let [state @(:state context)
        ids (coll/into-> (:slots doc) (:selected-bones state #{})
              (filter #(contains? (:selected-slots state #{}) (:id %))) (map :bone))]
    (conj ids (:id primary))))

(defn- transform-group [context before primary after]
  (let [ids (transform-selection context before primary)]
    (if (<= (count ids) 1)
      after
      (let [old-bones (pose context before)
            old-world (data/world-transforms old-bones)
            primary-world (data/world-transforms (pose context after))
            inverse (or (geometry/inverse-transform (get old-world (:id primary)))
                        (throw (ex-info "Cannot transform a group from a collapsed primary bone." {})))
            delta (geometry/compose-transforms (get primary-world (:id primary)) inverse)
            by-id (coll/into-> old-bones {} (map (juxt :id identity)))
            depth (fn bone-depth [bone]
                    (loop [parent (:parent bone) depth 0]
                      (if parent (recur (:parent (get by-id parent)) (inc depth)) depth)))
            ordered (sort-by depth (filterv #(contains? ids (:id %)) old-bones))
            rotation-delta (- (:rotation (entity (pose context after) (:id primary)))
                              (:rotation (get by-id (:id primary))))
            handedness (fn rotation-handedness [bone]
                         (if (or (nil? (:parent bone))
                                 (contains? #{"onlyTranslation" "noRotationOrReflection"} (:inherit bone)))
                           1.0
                           (let [[a b c d] (get old-world (:parent bone))]
                             (if (neg? (- (* a d) (* b c))) -1.0 1.0))))]
        (reduce (fn transform-selected-bone [result bone]
                  (let [worlds (data/world-transforms (pose context result))
                        desired (geometry/compose-transforms delta (get old-world (:id bone)))
                        current (entity (pose context result) (:id bone))
                        local (if (coll/every? #(< (abs (double %)) 1.0e-8)
                                               (mapv - desired (get worlds (:id bone))))
                                current
                                (constraints/compensate-bone current desired (get worlds (:parent bone))))
                        inherited (loop [child bone]
                                    (when (and (:parent child)
                                               (not (contains? #{"onlyTranslation" "noRotationOrReflection"} (:inherit child))))
                                      (or (contains? ids (:parent child)) (recur (get by-id (:parent child))))))
                        expected (+ (:rotation bone) (if inherited 0.0 (* rotation-delta (handedness (get by-id (:id primary))) (handedness bone))))
                        ;; Matrices lose turns. Restore the authored turn for
                        ;; each group root, including whole-turn edits.
                        local (if (and (= "animate" (:mode @(:state context)))
                                       (not= "world" (:coordinate-space @(:state context))))
                                (update local :rotation #(+ % (* 360.0 (Math/round (/ (- expected %) 360.0)))))
                                local)]
                    (reduce (fn apply-group-property [doc property]
                              (let [value (get local (keyword property))]
                                (if (< (abs (double (- value (get current (keyword property) 0.0)))) 1.0e-8)
                                  doc
                                  (change-bone-value context doc (:id bone) property value))))
                            result transform-properties))) after ordered)))))

(defn- change-displayed-value [context doc bone property value]
  (let [evaluated (evaluated-pose context doc)
        sampled (entity (:bones evaluated) (:id bone))
        space (:coordinate-space @(:state context) "parent")
        changes (tools/local-changes sampled (:transforms evaluated) space property value)]
    (compensate-edit context doc
                     (transform-group context doc bone
                                      (reduce-kv (fn [doc property value] (change-bone-value context doc (:id bone) (name property) value)) doc changes)))))

(declare change-mesh-value)

(defn- install-palette-number-preview! [context field property]
  (ui/user-data! field ::number-focus-target (:canvas context))
  (let [baseline (atom nil)]
    (ui/user-data! field ::number-preview
                   {:begin (fn begin-numeric-preview []
                             (reset! baseline (document context))
                             (swap! (:state context) assoc :drag {:numeric true :document @baseline}))
                    :preview (fn preview-numeric-value [value]
                               (when @baseline
                                 (attempt! context
                                           (fn apply-numeric-preview []
                                             (let [doc @baseline
                                                   result (if-let [frame (mesh-manipulator context doc)]
                                                            (change-mesh-value context doc frame property value)
                                                            (if-let [bone (selected-bone context doc)]
                                                              (change-displayed-value context doc bone property value) doc))]
                                               (swap! (:state context) assoc :draft result))))))
                    :finish (fn finish-numeric-preview []
                              (when-let [draft (:draft @(:state context))]
                                (attempt! context #(commit-pose! context draft)))
                              (reset! baseline nil)
                              (swap! (:state context) dissoc :drag :draft))
                    :cancel (fn cancel-numeric-preview []
                              (reset! baseline nil)
                              (swap! (:state context) dissoc :drag :draft))})))

(defn- select-tool! [context tool]
  (let [state @(:state context)]
    (if (and (= "create" tool) (not= "setup" (:mode state)))
      (message! context (tr context "create-setup-only"))
      (do
        (when (not= tool (:tool state))
          (swap! (:state context) dissoc :binding)
          (swap! (:state context) assoc :previous-tool (or (:tool state) "move") :tool tool))
        (swap! (:state context) assoc :rigging-panel (if (= "weights" tool) :weights :properties) :inspector-token nil)))))

(defn- fit! [context]
  (let [doc (document context)
        sampled (sampled-slots context doc)
        context (assoc context :sampled-slots sampled :sampled-deforms (:deforms sampled))
        transforms (:transforms (evaluated-pose context doc))
        attachment-points (into [] (comp (filter :attachment) (mapcat #(partitionv 2 (attachment-points context doc % transforms)))) (:slots sampled))
        points (if (pos? (count attachment-points)) attachment-points
                   (mapv #(point (get transforms (:id %)) [0.0 0.0]) (:bones doc)))
        xs (mapv first points) ys (mapv second points)
        left (reduce min -100.0 xs) right (reduce max 100.0 xs)
        bottom (reduce min -100.0 ys) top (reduce max 100.0 ys)
        ^Canvas canvas (:canvas context)
        zoom (max 0.05 (min 8.0 (/ (- (.getWidth canvas) 80.0) (max 1.0 (- right left)))
                            (/ (- (.getHeight canvas) 150.0) (max 1.0 (- top bottom)))))]
    (swap! (:state context) assoc :zoom zoom
           :pan-x (- (/ (.getWidth canvas) 2.0) (* zoom (/ (+ left right) 2.0)))
           :pan-y (+ (/ (- (.getHeight canvas) 70.0) 2.0) (* zoom (/ (+ bottom top) 2.0))))))

(defn- select-weight-bones! [context ids]
  (let [doc (document context)
        state @(:state context)
        slot (or (selected-slot context doc) (entity (:slots doc) (:weight-slot state)))
        ids (filterv (set (mapv :id (:bones doc))) ids)
        bound (set (mesh/binding-bones (:attachment slot)))]
    (swap! (:state context) assoc
           :selected-kind :slot :selected (:id slot) :weight-slot (:id slot)
           :selected-bones (set ids) :selected-slots #{(:id slot)}
           :tree-selection (mapv #(vector :bone %) ids)
           :weight-picked-bones ids :weight-bone (first ids)
           :weight-bones (set (filterv bound ids)) :inspector-token nil)))

(defn- set-selection! [context kind id]
  (if (and (= :bone kind) (= :weights (:rigging-panel @(:state context)))
           (not (:binding @(:state context)))
           (= "mesh" (get-in (selected-slot context (document context)) [:attachment :type])))
    (select-weight-bones! context [id])
    (swap! (:state context)
           (fn update-selection [s]
             (cond-> (assoc s :selected-kind kind :selected id :selected-attachment nil :tree-selection nil
                            :selected-bones (if (= :bone kind) #{id} #{})
                            :selected-slots (if (= :slot kind) #{id} #{})
                            :vertex 0 :vertices #{} :mesh-edge nil :mesh-pivot nil :lattice nil :bind-bones nil
                            :selected-key nil :selected-keys #{} :weight-picked-bones nil :inspector-token nil)
               (and (= :skins (:rigging-panel s))
                    (not (:inspector-locked s))
                    (contains? #{:bone :slot :ik :transform :path :physics :event} kind))
               (assoc :rigging-panel :properties))))))

(declare tree-attachments select-tree-attachment! sync-tree-selection!)

(defn- rename-entity! [context kind id new-id update-fn]
  (if-let [[slot name skin] (when (= :slot kind) (:selected-attachment @(:state context)))]
    (when (setup-change! context #(attachments/rename-placeholder % slot name new-id))
      (select-tree-attachment! context {:slot slot :id new-id :skin skin}))
    (when (setup-change! context #(update-fn % id {:id new-id}))
      (set-selection! context kind new-id)
      (when (= id (:weight-bone @(:state context)))
        (swap! (:state context) assoc :weight-bone new-id)))))

(defn- repair-selection! [context doc]
  (let [{:keys [selected-kind selected weight-bone]} @(:state context)
        entities (case selected-kind :event (mapv #(assoc % :id (:name %)) (events/definitions doc)) :bone (:bones doc) :slot (:slots doc) :ik (:ik doc) :transform (:transform doc) :path (:path doc) :physics (:physics doc) nil)]
    (when (and selected (not= :attachment selected-kind) (nil? (entity entities selected)))
      (set-selection! context :bone (:id (first (:bones doc)))))
    (when-let [[slot-id name skin] (:selected-attachment @(:state context))]
      (let [slot (entity (:slots doc) slot-id)
            entry (when slot (coll/first-where #(and (= name (:id %)) (= skin (:skin %))) (tree-attachments context doc slot)))
            current (when slot (entity (:slots (if (= "animate" (:mode @(:state context))) (sampled-slots context doc) doc)) slot-id))
            active (boolean (and (:attachment current) (= name (get-in current [:attachment :name] slot-id))))]
        (cond
          (nil? entry) (set-selection! context (when slot :slot) (:id slot))
          (not= active (= :slot (:selected-kind @(:state context))))
          (let [selection (:tree-selection @(:state context))]
            (select-tree-attachment! context entry)
            (when selection
              (sync-tree-selection! context
                                    (mapv (fn selection-entry [[kind id]]
                                            (if (= :attachment kind)
                                              (let [[slot name skin] id] {:kind kind :slot slot :id name :skin skin})
                                              {:kind kind :id id})) selection)))))))
    (when-let [slot (selected-slot context doc)]
      (let [count (quot (count (get-in slot [:attachment :vertices])) 2)]
        (swap! (:state context) update :vertices #(into #{} (filter (fn [index] (< index count))) %))))
    (when (and weight-bone (nil? (entity (:bones doc) weight-bone)))
      (swap! (:state context) dissoc :weight-bone))))

(defn- attach-image! [context]
  (attempt! context
            (fn []
              (when-not (= "setup" (:mode @(:state context)))
                (throw (ex-info (tr context "setup-edit-only") {})))
              (let [doc (baseline-document context)
                    bone (or (selected-bone context doc) (first (:bones doc)))
                    ^File file (dialogs/make-file-dialog (tr context "attach-image") [["PNG" "*.png"]]
                                                         (io/file (:project-root context) "image.png")
                                                         (.getWindow (.getScene ^Node (:root context))))]
                (when file
                  (let [folder (io/file (:project-root context) "skeleton_images")
                        target (io/file folder (.getName file))]
                    (.mkdirs folder)
                    (when-not (= (.getCanonicalFile file) (.getCanonicalFile target))
                      (when (and (.exists target) (not= (slurp file :encoding "ISO-8859-1") (slurp target :encoding "ISO-8859-1")))
                        (throw (ex-info (tr context "image-name-conflict") {})))
                      (io/copy file target))
                    (let [image (Image. (str (.toURI target)) false)
                          id (unique-id (:slots doc) "slot")]
                      (when (.isError image) (throw (ex-info (tr context "invalid-image") {})))
                      (commit! context (data/add-slot doc {:id id :bone (:id bone)
                                                           :attachment {:type "region" :path (str "/skeleton_images/" (.getName file))
                                                                        :width (.getWidth image) :height (.getHeight image)}}))
                      (set-selection! context :slot id)
                      (workspace/resource-sync! (:workspace context)))))))))

(defn- apply-weight! [context doc vertex bone-id weight]
  (when-not (= "setup" (:mode @(:state context)))
    (throw (ex-info (tr context "weights-setup-only") {})))
  (let [slot (selected-slot context doc)
        attachment (:attachment slot)
        transforms (data/world-transforms (:bones doc))
        attachment (if (:weights attachment) attachment
                       (assoc attachment :weights
                              (mapv (fn [[x y]] [{:bone (:bone slot) :weight 1.0 :x x :y y}])
                                    (partitionv 2 (:vertices attachment)))))
        result (mesh/set-weights attachment #{vertex} bone-id weight
                                 {:slot-transform (get transforms (:bone slot)) :bone-transforms transforms :bones (:bones doc)}
                                 (:locked-bones @(:state context) #{}))]
    (data/apply-mesh-edit doc (:id slot) result)))

(defn- mesh-selection [context attachment]
  (let [selection (:vertices @(:state context))]
    (if (pos? (count selection)) selection
        (set (range (quot (count (:vertices attachment)) 2))))))

(defn- mesh-binding [doc slot]
  (let [transforms (data/world-transforms (:bones doc))]
    {:slot-transform (get transforms (:bone slot)) :bone-transforms transforms :bones (:bones doc)}))

(defn- edit-mesh! [context operation]
  (when-not (= "setup" (:mode @(:state context)))
    (throw (ex-info (tr context "mesh-setup-only") {})))
  (let [doc (document context) slot (selected-slot context doc)
        result (operation (:attachment slot) (mesh-binding doc slot))]
    (commit! context (data/apply-mesh-edit doc (:id slot) result))
    (swap! (:state context) assoc :vertices (:selection result) :mesh-edge nil
           :vertex (or (first (sort (:selection result))) 0) :inspector-token nil)))

(defn- delete-vertices! [context]
  (let [{:keys [mesh-edge vertices]} @(:state context)]
    (when (or mesh-edge (pos? (count vertices)))
      (attempt! context
                #(edit-mesh! context (fn delete-mesh-selection [attachment _]
                                       (if mesh-edge
                                         (mesh/disconnect-vertices attachment mesh-edge)
                                         (mesh/delete-vertices attachment vertices)))))
      (swap! (:state context) dissoc :mesh-edge))))

(defn- transform-animation-vertices [context doc selection transform]
  (let [slot (selected-slot context doc)
        state @(:state context)
        transforms (:transforms (evaluated-pose context doc))
        sampled (sampled-slots context doc)
        animation-id (:id (animation context doc))
        frame (preview-value context :deform-buffer doc
                             [slot transforms selection animation-id (:time state) (:deforms sampled)]
                             (fn prepare-deform-buffer []
                               (let [attachment (:attachment slot)
                                     points (vec (partitionv 2 (attachment-points context doc slot transforms)))
                                     influences (or (coll/not-empty (:weights attachment))
                                                    (mapv (fn [_] [{:bone (:bone slot) :weight 1.0}]) points))
                                     base (double-array (or (get (:deforms sampled) (:id slot))
                                                            (data/deform-size attachment)))
                                     plan (loop [index 0 offset 0 result []]
                                            (if (= index (count points))
                                              result
                                              (let [bindings (influences index)
                                                    total (transduce (map :weight) + 0.0 bindings)
                                                    selected (contains? selection index)]
                                                (when (and selected (< (abs total) 1.0e-12))
                                                  (throw (ex-info "A vertex with zero total weight cannot be deformed. Bind it to a bone first." {:vertex index})))
                                                (recur (inc index) (+ offset (* 2 (count bindings)))
                                                       (reduce-kv
                                                         (fn [result binding-index {:keys [bone weight]}]
                                                           (if (or (not selected) (zero? weight))
                                                             result
                                                             (let [matrix (get transforms bone)
                                                                   origin (inverse-point matrix [0.0 0.0])
                                                                   x (inverse-point matrix [1.0 0.0])
                                                                   y (inverse-point matrix [0.0 1.0])]
                                                               (when-not (and origin x y) (throw (ex-info (tr context "singular-bone") {})))
                                                               (conj result [(+ offset (* 2 binding-index)) (points index)
                                                                             (mapv #(/ % total) (mapv - x origin))
                                                                             (mapv #(/ % total) (mapv - y origin))])))) result bindings)))))
                                     track (slots/deform-track doc animation-id (:id slot) (:time state))]
                                 {:base base :buffer (aclone base) :plan plan :track track})))
        ^doubles base (:base frame)
        ^doubles buffer (:buffer frame)]
    ;; The mutable scratch belongs to this view, never to an undo document.
    (System/arraycopy base 0 buffer 0 (alength base))
    (doseq [[offset [x y] [ax ay] [bx by]] (:plan frame)]
      (let [[tx ty] (point transform [x y])
            dx (- tx x) dy (- ty y)
            offset (long offset)]
        (aset-double buffer offset (+ (aget base offset) (* ax dx) (* bx dy)))
        (aset-double buffer (inc offset) (+ (aget base (inc offset)) (* ay dx) (* by dy)))))
    (slots/set-deform-track-keyframe doc animation-id (:track frame) (:time state) (vec buffer)
                                     (interpolation-at (:keys (:track frame)) (:time state) (:interpolation state)))))

(defn- transform-vertices [context doc selection transform]
  (when-not (editable-preview-attachment context doc)
    (throw (ex-info (tr context "preview-attachment-readonly") {})))
  (if (= "animate" (:mode @(:state context)))
    (transform-animation-vertices context doc selection transform)
    (let [slot (selected-slot context doc)
          attachment (:attachment slot)
          transforms (:transforms (evaluated-pose context doc))
          points (vec (partitionv 2 (attachment-points context doc slot transforms)))
          deltas (mapv #(mapv - (point transform %) %) points)
          influences (or (coll/not-empty (:weights attachment))
                         (mapv (fn [_] [{:bone (:bone slot) :weight 1.0}]) points))
          local-delta (fn local-delta [matrix delta]
                        (let [origin (inverse-point matrix [0.0 0.0]) end (inverse-point matrix delta)]
                          (when-not (and origin end) (throw (ex-info (tr context "singular-bone") {})))
                          (mapv - end origin)))
          offsets (mapv (fn [index bindings]
                          (if-not (contains? selection index)
                            (mapv (fn [_] [0.0 0.0]) bindings)
                            (let [total (transduce (map :weight) + 0.0 bindings)]
                              (when (< (abs total) 1.0e-12)
                                (throw (ex-info "A vertex with zero total weight cannot be deformed. Bind it to a bone first." {:vertex index})))
                              (mapv (fn [{:keys [bone weight]}]
                                      (if (zero? weight) [0.0 0.0]
                                          (local-delta (get transforms bone) (mapv #(/ % total) (deltas index))))) bindings))))
                        (range (count points)) influences)
          updated (assoc attachment :vertices
                         (coll/into-> (mapv (fn [index position]
                                              (if-not (contains? selection index) position
                                                      (mapv + position (local-delta (get transforms (:bone slot)) (deltas index)))))
                                            (range (count points)) (partitionv 2 (:vertices attachment))) [] cat))
          updated (cond-> updated
                    (:weights attachment)
                    (assoc :weights (mapv (fn [bindings changes]
                                            (mapv (fn [binding [dx dy]]
                                                    (-> binding (update :x + dx) (update :y + dy))) bindings changes))
                                          (:weights attachment) offsets)))]
      (if (= "mesh" (:type attachment))
        (data/apply-mesh-edit doc (:id slot)
                              {:mesh updated :selection selection
                               :vertex-map (mapv #(hash-map % 1.0) (range (count points))) :deform-policy :identity})
        (data/update-slot doc (:id slot) {:attachment updated})))))

(defn- drag-vertices [context doc selection start target]
  (let [[dx dy] (mapv - target start)]
    (transform-vertices context doc selection [1.0 0.0 0.0 1.0 dx dy])))

(defn- apply-lattice-deformation [context base-doc rest-world-verts deformed-world-verts]
  (when-not (editable-preview-attachment context base-doc)
    (throw (ex-info (tr context "preview-attachment-readonly") {})))
  (let [slot (selected-slot context base-doc)
        attachment (:attachment slot)
        state @(:state context)
        transforms (:transforms (evaluated-pose context base-doc))
        rest-pts (vec (partitionv 2 rest-world-verts))
        deformed-pts (vec (partitionv 2 deformed-world-verts))
        deltas (mapv (fn [[ox oy] [nx ny]] [(- (double nx) (double ox)) (- (double ny) (double oy))]) rest-pts deformed-pts)
        influences (or (coll/not-empty (:weights attachment))
                       (mapv (fn [_] [{:bone (:bone slot) :weight 1.0}]) rest-pts))
        local-delta (fn local-delta [matrix delta]
                      (let [origin (inverse-point matrix [0.0 0.0])
                            end (inverse-point matrix delta)]
                        (when-not (and origin end) (throw (ex-info (tr context "singular-bone") {})))
                        (mapv - end origin)))]
    (if (= "animate" (:mode state))
      (let [sampled (sampled-slots context base-doc)
            animation-id (:id (animation context base-doc))
            base-deform (vec (or (get (:deforms sampled) (:id slot))
                                 (repeat (data/deform-size attachment) 0.0)))
            track (slots/deform-track base-doc animation-id (:id slot) (:time state))
            next-deform (loop [idx 0 offset 0 acc (transient base-deform)]
                          (if (= idx (count rest-pts))
                            (persistent! acc)
                            (let [bindings (nth influences idx)
                                  total (transduce (map :weight) + 0.0 bindings)
                                  [dx dy] (nth deltas idx)]
                              (recur (inc idx) (+ offset (* 2 (count bindings)))
                                     (reduce-kv (fn [a b-idx {:keys [bone weight]}]
                                                  (if (or (zero? (double weight)) (< (abs total) 1.0e-12))
                                                    a
                                                    (let [[ldx ldy] (local-delta (get transforms bone) [(/ dx total) (/ dy total)])
                                                          pos (+ offset (* 2 b-idx))]
                                                      (-> a
                                                          (assoc! pos (+ (double (nth base-deform pos)) (double ldx)))
                                                          (assoc! (inc pos) (+ (double (nth base-deform (inc pos))) (double ldy)))))))
                                                acc bindings)))))]
        (slots/set-deform-track-keyframe base-doc animation-id track (:time state) next-deform
                                         (interpolation-at (:keys track) (:time state) (:interpolation state))))
      (let [offsets (mapv (fn [idx bindings]
                            (let [total (transduce (map :weight) + 0.0 bindings)
                                  [dx dy] (nth deltas idx)]
                              (if (< (abs total) 1.0e-12)
                                (mapv (fn [_] [0.0 0.0]) bindings)
                                (mapv (fn [{:keys [bone weight]}]
                                        (if (zero? (double weight))
                                          [0.0 0.0]
                                          (local-delta (get transforms bone) [(/ dx total) (/ dy total)])))
                                      bindings))))
                          (range (count rest-pts)) influences)
            updated (assoc attachment :vertices
                           (coll/into-> (mapv (fn [idx pos]
                                                (mapv + pos (local-delta (get transforms (:bone slot)) (nth deltas idx))))
                                              (range (count rest-pts)) (partitionv 2 (:vertices attachment)))
                             [] cat))
            updated (cond-> updated
                      (:weights attachment)
                      (assoc :weights (mapv (fn [bindings changes]
                                              (mapv (fn [binding [dx dy]]
                                                      (-> binding (update :x + dx) (update :y + dy)))
                                                    bindings changes))
                                            (:weights attachment) offsets)))]
        (data/apply-mesh-edit base-doc (:id slot)
                              {:mesh updated :selection (:vertices state #{})
                               :vertex-map (mapv #(hash-map % 1.0) (range (count rest-pts)))
                               :deform-policy :identity})))))

(defn- mesh-palette-values [context doc frame]
  (let [slot (selected-slot context doc)
        bone (entity (:bones doc) (:bone slot))
        transforms (:transforms (evaluated-pose context doc))
        coordinates (case (:coordinate-space @(:state context) "parent")
                      "world" [1.0 0.0 0.0 1.0 0.0 0.0]
                      "local" (get transforms (:id bone))
                      (get transforms (:parent bone) [1.0 0.0 0.0 1.0 0.0 0.0]))
        [x y] (inverse-point coordinates (:center frame))]
    {:x x :y y :rotation 0.0 :scale-x 1.0 :scale-y 1.0 :shear-x 0.0 :shear-y 0.0 :coordinates coordinates}))

(defn- change-mesh-value [context doc frame property value]
  (let [[px py] (:pivot frame)
        [[ax ay] [bx by]] (:axes frame)
        basis [ax ay bx by px py]
        values (mesh-palette-values context doc frame)
        angle (Math/toRadians value)
        transform (case property
                    "rotation" [(Math/cos angle) (Math/sin angle) (- (Math/sin angle)) (Math/cos angle) 0.0 0.0]
                    "scale-x" [value 0.0 0.0 1.0 0.0 0.0]
                    "scale-y" [1.0 0.0 0.0 value 0.0 0.0]
                    "shear-x" [1.0 (Math/tan angle) 0.0 1.0 0.0 0.0]
                    "shear-y" [1.0 0.0 (Math/tan angle) 1.0 0.0 0.0]
                    nil)
        transform (if transform
                    (geometry/compose-transforms basis (geometry/compose-transforms transform (geometry/inverse-transform basis)))
                    (let [[x y] (point (:coordinates values) [(if (= property "x") value (:x values))
                                                              (if (= property "y") value (:y values))])
                          [cx cy] (:center frame)]
                      [1.0 0.0 0.0 1.0 (- x cx) (- y cy)]))]
    (transform-vertices context doc (:selection frame) transform)))

(defn- brush-document [context doc target strength]
  (when-not (= "setup" (:mode @(:state context)))
    (throw (ex-info (tr context "weights-setup-only") {})))
  (let [state @(:state context) slot (selected-slot context doc)
        result (mesh/brush-weights (:attachment slot)
                                   {:mode (keyword (:brush-mode state)) :center target
                                    :radius (/ (:brush-radius state) (:zoom state))
                                    :strength strength :bone-id (or (:weight-bone state) (:bone slot))
                                    :bone-ids (coll/not-empty (:weight-bones state))
                                    :falloff 2.0 :feather (:brush-feather state 0.5) :selection (:vertices state) :locked-bones (:locked-bones state #{})}
                                   (mesh-binding doc slot))]
    (data/apply-mesh-edit doc (:id slot) result)))

(declare background-io! ensure-animation trace-mesh! open-mesh-preview! set-key!)

(defn- rebuild-mesh! [context operation]
  (attempt! context
            #(let [before (document context)
                   slot (selected-slot context before)
                   attachment (:attachment slot)
                   state @(:state context)]
               (when-not (= "setup" (:mode state))
                 (throw (ex-info (tr context "mesh-setup-only") {})))
               (background-io!
                 context
                 (fn []
                   (case operation
                     :generate (mesh/generate attachment {:iterations (:generate-iterations state 1)})
                     :reset (let [w (* 0.5 (:width attachment)) h (* 0.5 (:height attachment))]
                              (mesh/reset-vertices attachment [(- w) (- h) w h]))
                     :trace (mesh/trace-alpha attachment (animation-io/read-image-alpha (:project-root context) (:path attachment))
                                              {:threshold (:trace-threshold state 16)
                                               :simplify (:trace-simplify state 1.0)
                                               :padding (:trace-padding state 0)
                                               :bounds [(* -0.5 (:width attachment)) (* -0.5 (:height attachment))
                                                        (* 0.5 (:width attachment)) (* 0.5 (:height attachment))]})))
                 (fn [result]
                   (when-not (= before (document context))
                     (throw (ex-info "The document changed while rebuilding the mesh. Retry the operation." {})))
                   (commit! context (data/apply-mesh-edit before (:id slot) result))
                   (swap! (:state context) assoc :vertices #{} :vertex 0 :edge-start nil :selected-key nil :selected-keys #{} :inspector-token nil))))))

(defn- property-section [context id expanded nodes]
  (let [setup-only (contains? #{"property-constraint-setup" "property-constraint-offset" "property-physics-solver"} id)
        available (not (and setup-only (= "animate" (:mode @(:state context)))))]
    (doto (properties/section {:state (:state context)
                               :scope (select-keys @(:state context) [:selected-kind :mode])
                               :tr #(tr context %)}
                              id expanded nodes)
      (.setVisible available)
      (.setManaged available)
      (.setDisable (not available)))))

(defn- finish-binding! [context]
  (attempt! context
            (fn finish-binding []
              (let [{:keys [slot bones document]} (:binding @(:state context))
                    current (baseline-document context)
                    target (entity (:slots current) slot)]
                (when-not (and (= "setup" (:mode @(:state context))) (= document current)
                               (= "mesh" (get-in target [:attachment :type])) (pos? (count bones)))
                  (throw (ex-info (tr context "binding-incomplete") {})))
                (let [attachment (:attachment target)
                      binding (mesh-binding current target)
                      positive-bones (coll/into-> (:weights attachment) #{} cat
                                       (filter #(pos? (:weight %))) (map :bone))
                      initial-rigid (and (= #{(:bone target)} positive-bones)
                                         (coll/any? #(not= (:bone target) %) bones))
                      result (if initial-rigid
                               (mesh/bind-weights (:mesh (mesh/update-bindings attachment binding)) bones binding
                                                  {:max-influences (:weight-influence-limit @(:state context) 4)
                                                   :locked-bones (:locked-bones @(:state context) #{})})
                               (mesh/change-binding attachment bones binding))]
                  (commit! context (data/apply-mesh-edit current slot result)))
                (swap! (:state context) dissoc :binding)
                (set-selection! context :slot slot)
                (swap! (:state context) assoc :rigging-panel :weights :tool "weights" :weight-bone (first bones))))))

(defn- start-binding! [context]
  (attempt! context
            (fn start-binding []
              (let [doc (document context) state @(:state context)
                    slot (selected-slot context doc)
                    ids (if slot (mesh/binding-bones (:attachment slot))
                            (filterv (set (:selected-bones state)) (mapv :id (:bones doc))))]
                (when-not (and (= "setup" (:mode state))
                               (or (and slot (= "mesh" (get-in slot [:attachment :type]))
                                        (editable-preview-attachment context doc))
                                   (and (nil? slot) (pos? (count ids)))))
                  (throw (ex-info (tr context "binding-select-mesh") {})))
                (swap! (:state context) assoc :playing false :tool "weights" :rigging-panel :weights
                       :binding {:document doc :slot (:id slot) :bones ids} :inspector-token nil)))))

(defn- pick-binding! [context kind id]
  (let [state (:state context) binding (:binding @state)]
    (case kind
      :bone (swap! state update-in [:binding :bones]
                   (fn toggle-bone [ids]
                     (if (coll/any? #{id} ids) (filterv #(not= id %) ids) (conj ids id))))
      :slot (let [doc (document context) slot (entity (:slots doc) id)]
              (when (and (nil? (:slot binding)) (= "mesh" (get-in slot [:attachment :type])))
                (set-selection! context :slot id)
                (swap! state assoc-in [:binding :slot] id)))
      nil)
    (swap! state assoc :inspector-token nil)))

(defn- weight-setting [context id title value minimum maximum action]
  (let [^Slider slider (identify! (Slider. minimum maximum value) id)
        ^TextField field (doto (number-field (str id "-value") value
                                             (fn set-weight-value [v] (.setValue slider (max minimum (min maximum v)))))
                           (ui/add-style! "inspector-compact-number"))
        title-label (doto (label (tr context title))
                      (.setMinWidth 46.0)
                      (.setPrefWidth 52.0)
                      (.setMaxWidth 64.0)
                      (ui/add-style! "inspector-field-label"))]
    (.setMinWidth slider 24.0)
    (.setPrefWidth slider 80.0)
    (.setMinWidth field 48.0)
    (.setPrefWidth field 54.0)
    (.setMaxWidth field 58.0)
    (HBox/setHgrow slider Priority/ALWAYS)
    (.addListener (.valueProperty slider)
                  (reify ChangeListener
                    (changed [_ _ _ v]
                      (.setText field (format "%.1f" (double v)))
                      (action (double v)))))
    (doto (row [title-label field slider])
      (.setMinWidth 0.0)
      (HBox/setHgrow Priority/ALWAYS))))

(defn- prune-preview! [context]
  (let [before (document context) slot (selected-slot context before)
        selection (mesh-selection context (:attachment slot))
        options (atom {:threshold 0.02 :max-influences (:weight-influence-limit @(:state context) 4) :locked-bones (:locked-bones @(:state context) #{})})
        removed (label "")
        dialog (Dialog.)
        preview (fn preview-pruning []
                  (attempt! context
                            (fn []
                              (let [edit (mesh/prune-weights (:attachment slot) selection @options)
                                    after (data/apply-mesh-edit before (:id slot) edit)
                                    n (- (count (coll/into-> (get-in slot [:attachment :weights]) [] cat))
                                         (count (coll/into-> (get-in edit [:mesh :weights]) [] cat)))]
                                (.setText removed (str (tr context "prune-removed") " " n))
                                (swap! (:state context) assoc :draft after)))))]
    (.setTitle dialog (tr context "prune-weights"))
    (.initOwner dialog (.getWindow (.getScene ^Node (:canvas context))))
    (.addAll (.getStylesheets (.getDialogPane dialog)) ^java.util.Collection (.getStylesheets (.getScene ^Node (:canvas context))))
    (.setContent (.getDialogPane dialog)
                 (column [(weight-setting context "prune-bones" "bones" (double (:max-influences @options)) 1.0 64.0
                                          #(do (swap! options assoc :max-influences (long %)) (preview)))
                          (weight-setting context "prune-threshold" "weight-threshold" 2.0 0.0 100.0
                                          #(do (swap! options assoc :threshold (/ % 100.0)) (preview))) removed]))
    (.addAll (.getButtonTypes (.getDialogPane dialog)) ^java.util.Collection [ButtonType/OK ButtonType/CANCEL])
    (.setOnHidden dialog
                  (ui/event-handler _
                    (let [after (:draft @(:state context))]
                      (swap! (:state context) dissoc :draft)
                      (when (and (= ButtonType/OK (.getResult dialog)) after)
                        (attempt! context
                                  #(if (= before (baseline-document context))
                                     (commit! context after)
                                     (throw (ex-info (tr context "weight-preview-stale") {}))))))))
    (preview)
    (.show dialog)))

(defn- weld-weights! [context]
  (let [before (document context) slot (selected-slot context before)
        ids (set (mesh/binding-bones (:attachment slot)))
        targets (filterv (fn [candidate]
                           (let [bound (set (mesh/binding-bones (:attachment candidate)))]
                             (and (not= (:id slot) (:id candidate)) (>= (count bound) 2) (coll/every? ids bound)))) (:slots before))]
    (if (zero? (count targets))
      (message! context (tr context "weld-no-target"))
      (let [dialog (Dialog.) target (choice "weld-target" (mapv :id targets) (:id (first targets)) (fn [_]))
            overlap (doto (CheckBox. (tr context "weld-overlap")) (.setSelected true))]
        (.setTitle dialog (tr context "weld-weights"))
        (.initOwner dialog (.getWindow (.getScene ^Node (:canvas context))))
        (.addAll (.getStylesheets (.getDialogPane dialog)) ^java.util.Collection (.getStylesheets (.getScene ^Node (:canvas context))))
        (.setContent (.getDialogPane dialog) (column [target overlap]))
        (.addAll (.getButtonTypes (.getDialogPane dialog)) ^java.util.Collection [ButtonType/OK ButtonType/CANCEL])
        (.setOnHidden dialog
                      (ui/event-handler _
                        (when (= ButtonType/OK (.getResult dialog))
                          (attempt! context
                                    #(let [source (entity targets (.getValue ^ComboBox target))]
                                       (when-not (= before (document context)) (throw (ex-info (tr context "weight-preview-stale") {})))
                                       (commit! context (data/apply-mesh-edit before (:id slot)
                                                                              (mesh/weld-weights (:attachment slot) (mesh-selection context (:attachment slot)) (:attachment source)
                                                                                                 (mesh-binding before slot) (mesh-binding before source) (.isSelected overlap)))))))))
        (.show dialog)))))

(defn- open-mesh-setup! [context slot-id attachment-key action]
  (attempt! context
            (fn open-setup-tool []
              (let [doc (document context)
                    slot (selected-slot context doc)
                    setup-slot (entity (:slots doc) slot-id)]
                (require-current-inspector! context doc)
                (when-not (and (= slot-id (:id slot))
                               (= attachment-key (:preview-attachment-key slot))
                               (= (get-in slot [:attachment :name] slot-id)
                                  (get-in setup-slot [:attachment :name] slot-id))
                               (editable-preview-attachment context doc))
                  (throw (ex-info (tr context "preview-attachment-readonly") {})))
                (when (:pending-pose @(:state context))
                  (throw (ex-info (tr context "mesh-setup-pending") {})))
                (swap! (:state context) assoc :mode "setup" :playing false :tool "move"
                       :vertices #{} :vertex 0 :selected-key nil :selected-keys #{}
                       :mix-enabled false :mixer-enabled false :mix-transition nil :mix-state nil
                       :inspector-token nil)
                (action (dissoc context :inspector-selection :attachment-edit-key :sampled-slots))))))

(defn- open-topology! [context]
  (open-mesh-preview! context true))

(defn- weights-inspector [context doc]
  (let [state @(:state context) binding (:binding state)
        slot (selected-slot context doc)
        attachment (:attachment slot)
        _ (when (not= (:id slot) (:weight-slot state))
            (swap! (:state context)
                   (fn change-weight-slot [s]
                     (-> s (assoc-in [:weight-locks (:weight-slot s)] (:locked-bones s #{}))
                         (assoc :weight-slot (:id slot) :locked-bones (get-in s [:weight-locks (:id slot)] #{}) :weight-bones #{} :weight-picked-bones nil)))))
        state @(:state context)
        editable (and (= "setup" (:mode state)) (= "mesh" (:type attachment))
                      (editable-preview-attachment context doc))
        ids (if binding (:bones binding) (mesh/binding-bones attachment))
        weighted (pos? (count ids))
        picked (filterv (set (mapv :id (:bones doc))) (:weight-picked-bones state []))
        selected-bound (filterv (set ids) picked)
        unbound (filterv (complement (set ids)) picked)
        bone (if (coll/any? #{(:weight-bone state)} ids) (:weight-bone state) (first ids))
        active-bones (if (:weight-picked-bones state)
                       (set selected-bound)
                       (or (coll/not-empty (set (filterv (set ids) (vec (:weight-bones state))))) #{bone}))
        ^ListView bones (doto (identify! (ListView. (FXCollections/observableArrayList ^java.util.Collection ids)) "weight-bone-list")
                          (.setPrefHeight 240.0) (.setMinHeight 120.0) (.setMaxHeight Double/MAX_VALUE) (.setFixedCellSize 26.0))
        run-edit (fn run-weight-edit [operation]
                   (attempt! context #(edit-mesh! context operation)))
        selection (mesh-selection context attachment)
        average (if (zero? (count selection)) 0.0
                    (/ (transduce (map (fn [index] (transduce (comp (filter #(contains? active-bones (:bone %))) (map :weight)) + 0.0 (get (:weights attachment) index)))) + 0.0 selection)
                       (count selection)))
        assign! (fn assign-direct-weight [percent]
                  (let [weight (max 0.0 (min 1.0 (/ percent 100.0)))]
                    (swap! (:state context) assoc :weight weight)
                    (run-edit (fn [mesh binding] (mesh/set-weight-group mesh selection active-bones weight binding (:locked-bones @(:state context) #{}))))))
        ^Slider slider (identify! (Slider. 0.0 100.0 (* 100.0 average)) "direct-weight-slider")
        automatic (properties/icon-button!
                    (button context "auto-weights" "auto-weights"
                            #(run-edit (fn [mesh binding]
                                         (mesh/bind-weights mesh ids binding {:selection selection :max-influences (:weight-influence-limit @(:state context) 4)
                                                                              :selected-bones (:weight-bones @(:state context))
                                                                              :locked-bones (:locked-bones @(:state context) #{})}))))
                    :auto-weights)
        smooth (properties/icon-button!
                 (button context "smooth-weights" "smooth-weights"
                         #(run-edit (fn [mesh binding] (mesh/smooth-weights mesh selection 0.5 binding (:locked-bones @(:state context) #{})))))
                 :smooth-weights)
        prune (properties/icon-button!
                (button context "prune-weights" "prune-weights"
                        #(prune-preview! context))
                :prune-weights)
        remove (doto ^Button (properties/icon-action!
                               (button context "unbind-bone" "unbind-bone"
                                       #(if binding (pick-binding! context :bone (.getSelectedItem (.getSelectionModel bones)))
                                            (run-edit (fn [mesh binding]
                                                        (mesh/change-binding mesh (filterv (complement (set selected-bound)) ids) binding)))))
                               :unbind-bone)
                 (ui/add-style! "inspector-icon-danger"))
        bind-selected (doto ^Button (properties/icon-action!
                                      (button context "bind-selected-bones" "bind-mesh"
                                              #(run-edit (fn add-selected-bones [attachment binding]
                                                           (mesh/change-binding attachment (into (vec ids) unbound) binding))))
                                      :bind-mesh)
                        (ui/add-style! "inspector-action-primary")
                        (.setVisible (and (not binding) (pos? (count unbound))))
                        (.setManaged (and (not binding) (pos? (count unbound))))
                        (.setDisable (not editable)))
        copy (properties/icon-button!
               (button context "copy-weights" "copy-weights"
                       #(swap! (:state context) assoc :weight-clipboard
                               (mapv (fn [index] (coll/into-> (get (:weights attachment) index) {} (map (juxt :bone :weight)))) (sort selection))))
               :copy)
        paste (properties/icon-button!
                (button context "paste-weights" "paste-weights"
                        #(run-edit (fn [mesh binding] (mesh/paste-weights mesh selection (:weight-clipboard @(:state context)) binding (:locked-bones @(:state context) #{})))))
                :paste)
        swap (properties/icon-button!
               (button context "swap-weights" "swap-weights"
                       #(run-edit (fn [mesh binding]
                                    (let [[a b] (vec active-bones)
                                          copied (mapv (fn [index]
                                                         (let [values (coll/into-> (get (:weights mesh) index) {} (map (juxt :bone :weight)))]
                                                           (assoc values a (get values b 0.0) b (get values a 0.0)))) (sort selection))]
                                      (mesh/paste-weights mesh selection copied binding (:locked-bones @(:state context) #{}))))))
               :swap)
        update (doto ^Button (properties/icon-button!
                               (button context "update-bindings" "update-bindings" #(run-edit mesh/update-bindings))
                               :update-bindings)
                 (.setDisable (not (and editable weighted (not binding)))))
        weld (doto ^Button (properties/icon-button!
                             (button context "weld-weights" "weld-weights" #(weld-weights! context))
                             :weld-weights)
               (.setDisable (not (and editable weighted (not binding)))))
        ^ComboBox mode (choice "brush-mode" ["direct" "add" "subtract" "replace"] (:brush-mode state "direct")
                               #(swap! (:state context) assoc :brush-mode % :tool "weights" :inspector-token nil))
        display-toggles (properties/icon-group
                          (mapv (fn [[key title icon-kind default]]
                                  (let [toggle (doto (identify! (ToggleButton. (tr context title)) title)
                                                 (.setSelected (boolean (get state key default)))
                                                 (.setOnAction (ui/event-handler event
                                                                 (swap! (:state context) assoc key (.isSelected ^ToggleButton (.getSource event))))))]
                                    (properties/icon-button! toggle icon-kind)))
                                [[:weight-pies "weight-pies" :weight-pies true]
                                 [:weight-overlay "weight-overlay" :weight-overlay false]
                                 [:weight-selected-only "weight-selected-only" :weight-selected-only false]]))
        direct-field (doto (number-field "direct-weight-percent" (* 100.0 average) assign!)
                       (ui/add-style! "inspector-compact-number")
                       (.setMinWidth 48.0) (.setPrefWidth 54.0) (.setMaxWidth 58.0)
                       (.setDisable (not (and editable weighted (pos? (count active-bones))))))
        mode-label (doto (label (tr context "weight-mode"))
                     (.setMinWidth 46.0) (.setPrefWidth 52.0) (.setMaxWidth 64.0)
                     (ui/add-style! "inspector-field-label"))
        percent-label (doto (label (tr context "weight-percent"))
                        (.setMinWidth 46.0) (.setPrefWidth 52.0) (.setMaxWidth 64.0)
                        (ui/add-style! "inspector-field-label"))
        bones-header (doto (HBox. 6.0)
                       (.setAlignment Pos/CENTER_LEFT)
                       (ui/add-style! "weight-list-header"))
        bones-title (doto (label (tr context "weight-bones-label"))
                      (.setMinWidth 0.0) (.setMaxWidth Double/MAX_VALUE))
        bones-count (doto (label (str (count ids)))
                      (ui/add-style! "weight-list-count"))
        bones-footer (doto (HBox. 5.0)
                       (.setAlignment Pos/CENTER_LEFT)
                       (ui/add-style! "weight-footer-bar"))
        bones-block (doto (VBox. 0.0) (.setMinWidth 0.0))]
    (when (:weight-picked-bones state)
      (swap! (:state context) assoc :weight-bones (set selected-bound)))
    (when (and (nil? (:weight-picked-bones state)) bone (not (contains? (or (coll/not-empty (:weight-bones state)) #{(:weight-bone state)}) bone)))
      (swap! (:state context) assoc :weight-bone bone))
    (properties/translate-choice! mode #(tr context %) {"direct" "weight-direct" "add" "weight-add" "subtract" "weight-subtract" "replace" "weight-replace" "smooth" "smooth-weights"})
    (.setMinWidth slider 30.0) (.setPrefWidth slider 90.0)
    (.setPrefWidth mode 84.0) (.setMinWidth mode 70.0) (.setMaxWidth mode Double/MAX_VALUE)
    (HBox/setHgrow mode Priority/ALWAYS)
    (HBox/setHgrow slider Priority/ALWAYS)
    (HBox/setHgrow bones-title Priority/ALWAYS)
    (.addListener (.valueChangingProperty slider)
                  (reify ChangeListener
                    (changed [_ _ was-changing changing]
                      (when (and was-changing (not changing)) (assign! (.getValue slider))))))
    (.addListener (.valueProperty slider)
                  (reify ChangeListener
                    (changed [_ _ old value]
                      (when (and (not (.isValueChanging slider)) (not= old value))
                        (assign! (double value))))))
    (.setSelectionMode (.getSelectionModel bones) SelectionMode/MULTIPLE)
    (doseq [id (if (:weight-picked-bones state) selected-bound (:weight-bones state)) :when (coll/any? #{id} ids)]
      (.select (.getSelectionModel bones) ^Object id))
    (when-let [id (first selected-bound)] (.scrollTo bones ^Object id))
    (.addListener (.getSelectedItems (.getSelectionModel bones))
                  (reify ListChangeListener
                    (onChanged [_ _]
                      (let [selected (set (.getSelectedItems (.getSelectionModel bones)))]
                        (select-weight-bones! context (filterv selected ids))))))
    (.setOnMouseClicked bones
                        (ui/event-handler event
                          (when (= MouseButton/SECONDARY (.getButton ^MouseEvent event))
                            (when-let [id (.getSelectedItem (.getSelectionModel bones))]
                              (set-selection! context :bone id)))))
    (.setCellFactory bones
                     (reify javafx.util.Callback
                       (call [_ _]
                         (proxy [javafx.scene.control.ListCell] []
                           (updateItem [item empty-cell]
                             (proxy-super updateItem item empty-cell)
                             (.setText ^javafx.scene.control.ListCell this nil)
                             (.setGraphic ^javafx.scene.control.ListCell this
                                          (when-not empty-cell
                                            (let [locked (contains? (:locked-bones state) item)
                                                  ^Color color (weight-color item)
                                                  values (mapv (fn [index] (:weight (coll/first-where #(= item (:bone %)) (get (:weights attachment) index)) 0.0))
                                                               (sort selection))
                                                  value (first values)
                                                  uniform (coll/every? #(= value %) values)
                                                  ratio (if (and (not binding) value uniform) (max 0.0 (min 1.0 (double value))) 0.0)
                                                  r (int (* 255.0 (.getRed color)))
                                                  g (int (* 255.0 (.getGreen color)))
                                                  b (int (* 255.0 (.getBlue color)))
                                                  bar (doto (Region.)
                                                        (.setMouseTransparent true)
                                                        (.setStyle (format "-fx-background-color: rgba(%d,%d,%d,0.22); -fx-background-radius: 2;" r g b)))
                                                  swatch (doto (Circle. 4.0)
                                                           (.setFill color)
                                                           (.setStroke (Color/web "#26282b"))
                                                           (.setStrokeWidth 1.0))
                                                  lock-button (doto (Button.)
                                                                (.setFocusTraversable false)
                                                                (.setContentDisplay ContentDisplay/GRAPHIC_ONLY)
                                                                (.setGraphic (properties/icon (if locked :lock-closed :lock-open)))
                                                                (.setTooltip (Tooltip. (tr context "lock-weight-bone")))
                                                                (ui/add-style! "weight-lock-button")
                                                                (.setOnAction (ui/event-handler _
                                                                                (swap! (:state context) update :locked-bones
                                                                                       (if (contains? (:locked-bones @(:state context)) item) disj (fnil conj #{})) item)
                                                                                (swap! (:state context) assoc :inspector-token nil))))
                                                  name-label (doto (Label. (str item))
                                                               (.setMinWidth 0.0) (.setMaxWidth Double/MAX_VALUE))
                                                  percent-text (when (and (not binding) value)
                                                                 (if uniform (format "%.1f%%" (* 100.0 (double value))) "*"))
                                                  percent-label (doto (Label. (or percent-text ""))
                                                                  (ui/add-style! "weight-percent-label"))
                                                  content-row (doto (HBox. 5.0)
                                                                (.setAlignment Pos/CENTER_LEFT)
                                                                (.setMinWidth 0.0))
                                                  holder (doto (StackPane.)
                                                           (.setAlignment Pos/CENTER_LEFT)
                                                           (.setMinWidth 0.0))]
                                              (when locked (ui/add-style! lock-button "weight-lock-button-locked"))
                                              (when (and percent-text (or (not uniform) (pos? (double value))))
                                                (ui/add-style! percent-label "weight-percent-active"))
                                              (HBox/setHgrow name-label Priority/ALWAYS)
                                              (.addAll (.getChildren content-row) ^java.util.Collection [swatch lock-button name-label percent-label])
                                              (.bind (.prefWidthProperty bar) (.multiply (.widthProperty holder) (double ratio)))
                                              (.bind (.maxWidthProperty bar) (.prefWidthProperty bar))
                                              (.setMinHeight bar 20.0) (.setPrefHeight bar 20.0)
                                              (.addAll (.getChildren holder) ^java.util.Collection [bar content-row])
                                              holder))))))))
    (doseq [^Button button [automatic smooth prune remove]]
      (.setDisable button (not (and editable weighted (not binding)))))
    (.setVisible remove (or (boolean binding) (pos? (count selected-bound))))
    (.setManaged remove (or (boolean binding) (pos? (count selected-bound))))
    (.setDisable remove (or (not weighted) (and (not binding) (not editable))))
    (VBox/setVgrow bones Priority/ALWAYS)
    (VBox/setVgrow bones-block Priority/ALWAYS)
    (.setMinWidth bones 0.0)
    (.setDisable copy (not weighted))
    (.setDisable paste (not (and editable weighted (coll/not-empty (:weight-clipboard state)))))
    (.setDisable swap (not (and editable (= 2 (count active-bones)))))
    (.addAll (.getChildren bones-header) ^java.util.Collection
             [(properties/icon :bone) bones-title bones-count (properties/icon-group [copy paste swap])])
    (.addAll (.getChildren bones-footer) ^java.util.Collection
             (if binding
               [(doto ^Button (properties/icon-action! (button context "finish-binding" "finish-binding" #(finish-binding! context)) :confirm)
                  (ui/add-style! "inspector-action-primary")
                  (.setMaxWidth Double/MAX_VALUE)
                  (HBox/setHgrow Priority/ALWAYS))
                (doto ^Button (properties/icon-action! (button context "cancel-binding" "cancel" #(swap! (:state context) dissoc :binding)) :cancel)
                  (.setMaxWidth Double/MAX_VALUE)
                  (HBox/setHgrow Priority/ALWAYS))]
               [(doto ^Button (properties/icon-action! (button context "bind-mesh" "bind-mesh" #(start-binding! context)) :bind-mesh)
                  (.setVisible (zero? (count picked))) (.setManaged (zero? (count picked)))
                  (.setMaxWidth Double/MAX_VALUE) (HBox/setHgrow Priority/ALWAYS)
                  (.setDisable (not= "setup" (:mode state))))
                (doto ^Button bind-selected (.setMaxWidth Double/MAX_VALUE) (HBox/setHgrow Priority/ALWAYS))
                (doto ^Button remove (.setMaxWidth Double/MAX_VALUE) (HBox/setHgrow Priority/ALWAYS))]))
    (.addAll (.getChildren bones-block) ^java.util.Collection [bones-header bones bones-footer])
    (into
      (cond-> [(if binding
                 (doto (properties/entity-header :weights [(doto (label (tr context "binding-pick-help")) (.setWrapText true))])
                   (ui/add-style! "weight-binding-banner"))
                 (properties/entity-header :mesh
                                           [(doto (label (if slot (:id slot) (tr context "binding-select-mesh")))
                                              (.setMinWidth 0.0) (.setMaxWidth Double/MAX_VALUE))
                                            display-toggles]))]
        (and (= "animate" (:mode state)) (= "mesh" (:type attachment)))
        (conj (doto ^Button (properties/icon-action!
                              (button context "setup-rebind" "setup-rebind-short"
                                      #(open-mesh-setup! context (:id slot) (:preview-attachment-key slot)
                                                         (fn open-weights [context] (select-tool! context "weights"))))
                              :rebind-setup)
                (.setMaxWidth Double/MAX_VALUE)
                (.setTooltip (Tooltip. (tr context "setup-rebind"))))))
      (concat
        (when (not binding)
          [(properties/card-block
             [(row [mode-label mode])
              (if (= "direct" (:brush-mode state "direct"))
                (row [percent-label direct-field
                      (doto slider (.setDisable (not (and editable weighted (pos? (count active-bones))))))])
                (column [(weight-setting context "brush-strength" "weight-strength" (* 100.0 (:brush-strength state 0.25)) 0.0 100.0
                                         #(swap! (:state context) assoc :brush-strength (/ % 100.0)))
                         (weight-setting context "brush-radius" "weight-size" (:brush-radius state 40.0) 1.0 500.0
                                         #(swap! (:state context) assoc :brush-radius %))
                         (weight-setting context "brush-feather" "weight-feather" (* 100.0 (:brush-feather state 0.5)) 0.0 100.0
                                         #(swap! (:state context) assoc :brush-feather (/ % 100.0)))]))
              (weight-setting context "weight-influences" "weight-influences" (double (:weight-influence-limit state 4)) 1.0 64.0
                              #(swap! (:state context) assoc :weight-influence-limit (long %)))])
           (properties/action-grid [automatic smooth prune weld update])])
        [bones-block]))))

(defn- surface-lattice-section [context]
  (let [state @(:state context)
        rebuild! (fn rebuild-lattice []
                   (swap! (:state context) dissoc :lattice)
                   (when (:lattice-enabled @(:state context))
                     (active-lattice context (document context))))]
    (property-section context "surface-lattice" (boolean (:lattice-enabled state))
                      [(doto (identify! (CheckBox. (tr context "lattice-enable")) "lattice-enable")
                         (.setSelected (boolean (:lattice-enabled state)))
                         (.setOnAction (ui/event-handler event
                                         (let [enabled (.isSelected ^CheckBox (.getSource event))]
                                           (swap! (:state context) assoc :lattice-enabled enabled :lattice nil :inspector-token nil)
                                           (when enabled (active-lattice context (document context)))))))
                       (properties/field-row ""
                                             [(label (tr context "lattice-cols"))
                                              (number-field "lattice-cols" (double (:lattice-cols state 2))
                                                            #(do (swap! (:state context) assoc :lattice-cols (long (max 1 (min 6 %))))
                                                                 (rebuild!)))
                                              (label (tr context "lattice-rows"))
                                              (number-field "lattice-rows" (double (:lattice-rows state 2))
                                                            #(do (swap! (:state context) assoc :lattice-rows (long (max 1 (min 6 %))))
                                                                 (rebuild!)))])
                       (doto (button context "lattice-reset" "lattice-reset" #(rebuild!))
                         (.setMaxWidth Double/MAX_VALUE))
                       (doto (label (tr context "lattice-help")) (.setWrapText true) (ui/add-style! "inspector-muted-label"))])))

(defn- mesh-tools [context _doc slot field]
  (let [state @(:state context) attachment (:attachment slot)
        selection #(mesh-selection context attachment)
        locked (:locked-bones state #{})
        run-edit (fn [f] (attempt! context #(edit-mesh! context f)))
        mode-bar (doto (HBox. 2.0)
                   (.setAlignment Pos/CENTER_LEFT)
                   (ui/add-style! "inspector-segmented"))]
    (.addAll (.getChildren mode-bar) ^java.util.Collection
             (mapv (fn mesh-mode-button [[mode icon-kind]]
                     (doto ^ToggleButton (properties/icon-action!
                                           (doto (identify! (ToggleButton. (tr context (str "mesh-mode-" mode))) (str "mesh-mode-" mode))
                                             (.setSelected (and (= "mesh" (:tool state)) (= mode (:mesh-mode state "modify"))))
                                             (.setMaxWidth Double/MAX_VALUE)
                                             (.setOnAction (ui/event-handler _
                                                             (swap! (:state context) assoc :mesh-mode mode :tool "mesh" :mesh-edge nil :inspector-token nil))))
                                           icon-kind)
                       (HBox/setHgrow Priority/ALWAYS)))
                   [["modify" :mesh-modify] ["create" :mesh-create] ["delete" :mesh-delete]]))
    [(property-section context "edit-mesh" (= "mesh" (:tool state))
                       [mode-bar
                        (doto (label (tr context "mesh-edit-help")) (.setWrapText true) (ui/add-style! "inspector-muted-label"))
                        (properties/action-grid
                          [(properties/icon-button!
                             (button context "split-edge" "split-edge"
                                     #(run-edit (fn [attachment _]
                                                  (let [indices (vec (sort (:vertices @(:state context))))]
                                                    (when-not (= 2 (count indices)) (throw (ex-info (tr context "select-edge") {})))
                                                    (mesh/split-edge attachment indices 0.5)))))
                             :split-edge)
                           (doto ^Button (properties/icon-button!
                                           (button context "delete-vertices" "delete-vertices" #(delete-vertices! context))
                                           :delete)
                             (ui/add-style! "inspector-icon-danger"))
                           (properties/icon-button!
                             (button context "connect-edge" "connect-edge"
                                     #(run-edit (fn [attachment _] (mesh/connect-vertices attachment (vec (sort (:vertices @(:state context))))))))
                             :connect-edge)
                           (properties/icon-button!
                             (button context "disconnect-edge" "disconnect-edge"
                                     #(run-edit (fn [attachment _] (mesh/disconnect-vertices attachment (vec (sort (:vertices @(:state context))))))))
                             :disconnect-edge)])
                        (field "generate-iterations" "generate-iterations" (:generate-iterations state 1)
                               #(swap! (:state context) assoc :generate-iterations (max 1 (min 8 (int %)))))
                        (properties/action-grid
                          [(properties/icon-button!
                             (button context "generate-mesh" "generate-mesh" #(rebuild-mesh! context :generate))
                             :generate-mesh)
                           (properties/icon-button!
                             (button context "reset-mesh" "reset-mesh" #(rebuild-mesh! context :reset))
                             :reset-mesh)])])
     (property-section context "trace-mesh" false
                       [(doto ^Button (properties/icon-action!
                                        (button context "trace-mesh" "trace-title" #(trace-mesh! context))
                                        :smart-mesh)
                          (.setMaxWidth Double/MAX_VALUE))
                        (doto (label (tr context "smart-mesh-help")) (.setWrapText true) (ui/add-style! "inspector-muted-label"))])
     (property-section context "mirror-weights" false
                       [(properties/field-row ""
                                              [(choice "mirror-axis" ["x" "y"] (:mirror-axis state "x") #(swap! (:state context) assoc :mirror-axis %))
                                               (number-field "mirror-origin" (:mirror-origin state 0.0) #(swap! (:state context) assoc :mirror-origin %))])
                        (properties/field-row (tr context "mirror-bones")
                                              [(text-field "mirror-bones" (:mirror-bones state "") #(swap! (:state context) assoc :mirror-bones %))])
                        (doto ^Button (properties/icon-action!
                                        (button context "mirror-weights" "mirror-weights"
                                                #(run-edit (fn [attachment binding]
                                                             (let [state @(:state context)
                                                                   pairs (into [] (comp (map string/trim) (remove string/blank?)
                                                                                        (map (fn [pair]
                                                                                               (let [ids (mapv string/trim (string/split pair #":"))]
                                                                                                 (when-not (= 2 (count ids)) (throw (ex-info (tr context "mirror-pair-error") {})))
                                                                                                 ids)))) (string/split (:mirror-bones state "") #","))
                                                                   mapping (into {} (mapcat (fn [[a b]] [[a b] [b a]])) pairs)]
                                                               (mesh/mirror-weights attachment (selection) (keyword (:mirror-axis state "x")) (:mirror-origin state 0.0)
                                                                                    mapping (assoc binding :locked-bones locked))))))
                                        :mirror)
                          (.setMaxWidth Double/MAX_VALUE))])
     (surface-lattice-section context)]))

(defn- path-inspector [context doc slot field]
  (let [attachment (:attachment slot)
        state @(:state context)
        points (partitionv 2 (attachment-points context doc slot (:transforms (evaluated-pose context doc))))
        index (min (dec (count points)) (:vertex state))
        update-attachment (fn [changes] (setup-change! context #(data/update-slot % (:id slot) {:attachment (merge attachment changes)})))
        icon-kind (case (:type attachment) "path" :path "clipping" :clipping :boundingbox)
        point-number (fn path-axis-number [axis property]
                       (number-field (str "path-point-" property) (get (nth points index) axis)
                                     #(pose-change! context (fn [d]
                                                              (let [slot (selected-slot context d)
                                                                    current (nth (partitionv 2 (attachment-points context d slot (:transforms (evaluated-pose context d)))) index)]
                                                                (drag-vertices context d #{index} current (assoc current axis %)))))))]
    [(properties/entity-header icon-kind
                               [(text-field "slot-name" (or (second (:selected-attachment @(:state context))) (:id slot))
                                            #(rename-entity! context :slot (:id slot) % data/update-slot))])
     (properties/field-row (tr context "bone")
                           [(choice "slot-bone" (mapv :id (:bones doc)) (:bone slot)
                                    #(setup-change! context (fn [d] (data/update-slot d (:id slot) {:bone %}))))])
     (doto (identify! (CheckBox. (tr context "closed-path")) "path-closed")
       (.setVisible (= "path" (:type attachment)))
       (.setManaged (= "path" (:type attachment)))
       (.setSelected (boolean (:closed attachment)))
       (.setDisable (= "animate" (:mode state)))
       (.setOnAction (ui/event-handler event (update-attachment {:closed (.isSelected ^CheckBox (.getSource event))}))))
     (doto (identify! (CheckBox. (tr context "constant-speed")) "path-constant-speed")
       (.setVisible (= "path" (:type attachment)))
       (.setManaged (= "path" (:type attachment)))
       (.setSelected (boolean (:constant-speed attachment)))
       (.setDisable (= "animate" (:mode state)))
       (.setOnAction (ui/event-handler event (update-attachment {:constant-speed (.isSelected ^CheckBox (.getSource event))}))))
     (field "vertex-index" "vertex" index #(swap! (:state context) assoc :vertex (max 0 (min (dec (count points)) (long %))) :vertices #{(max 0 (min (dec (count points)) (long %)))} :inspector-token nil))
     (properties/field-row (tr context "position")
                           [(properties/axis-fields [["X" (point-number 0 "x")] ["Y" (point-number 1 "y")]])])
     (doto ^Button (properties/icon-action!
                     (button context "edit-path" (if (= "path" (:type attachment)) "edit-path" "edit-vertices") #(swap! (:state context) assoc :tool "path"))
                     :path-shape)
       (.setMaxWidth Double/MAX_VALUE))]))

(defn- event-inspector [context doc field]
  (let [{:keys [selected time]} @(:state context)
        definition (coll/first-where #(= selected (:name %)) (events/definitions doc))
        frame (coll/first-where #(and (= selected (:name %)) (== time (:time %)))
                                (when-let [animation (animation context doc)] (events/keyframes doc (:id animation))))
        update-default (fn update-event-default [changes]
                         (change! context #(if (contains? changes :audio)
                                             (audio/assign-file % selected (:audio changes))
                                             (events/update-definition % selected changes))))
        update-key (fn update-event-key [changes]
                     (change! context #(events/set-keyframe % (:id (animation context %)) (merge frame changes))))
        fields (fn event-fields [prefix values update-values]
                 [(field (str prefix "int") "event-int" (:int values 0) #(update-values {:int (long %)}))
                  (field (str prefix "float") "event-float" (:float values 0.0) #(update-values {:float %}))
                  (properties/field-row (tr context "event-string")
                                        [(text-field (str prefix "string") (:string values "") #(update-values {:string %}))])
                  (field (str prefix "volume") "audio-volume" (:volume values 1.0) #(update-values {:volume (max 0.0 %)}))
                  (field (str prefix "balance") "audio-balance" (:balance values 0.0) #(update-values {:balance (max -1.0 (min 1.0 %))}))])]
    (into [(properties/entity-header :event
                                     [(text-field "event-name" selected
                                                  (fn rename-event [name]
                                                    (when (change! context #(events/update-definition % selected {:name name}))
                                                      (set-selection! context :event name))))
                                      (properties/key-button!
                                        (button context "event-key" "event-key"
                                                (fn insert-event-key []
                                                  (change! context
                                                           (fn [doc]
                                                             (let [doc (ensure-animation doc)]
                                                               (events/set-keyframe doc (:id (animation context doc))
                                                                                    {:name selected :time (:time @(:state context))}))))))
                                        (boolean frame) nil)])
           (doto (label (tr context "event-defaults")) (ui/add-style! "inspector-field-label"))]
          (into (fields "event-default-" definition update-default)
                (cond-> [(properties/field-row (tr context "audio-file")
                                               [(text-field "event-audio" (:audio definition "") #(update-default {:audio %}))
                                                (properties/icon-group
                                                  [(properties/icon-button!
                                                     (button context "import-audio" "import-audio"
                                                             (fn import-event-audio []
                                                               (when-let [file (dialogs/make-file-dialog (tr context "import-audio") [["Audio" "*.wav" "*.mp3" "*.ogg" "*.aiff" "*.m4a"]]
                                                                                                         (io/file (:project-root context) "event.wav") (.getWindow (.getScene ^Node (:root context))))]
                                                                 (background-io! context #(audio/import-file! (:project-root context) file)
                                                                                 (fn audio-imported [path] (update-default {:audio path}) (workspace/resource-sync! (:workspace context)))))))
                                                     :import-audio)
                                                   (properties/icon-button!
                                                     (button context "preview-audio" "preview-audio" #((:play! (:audio context)) doc (merge definition frame)))
                                                     :play-audio)])])]
                  frame
                  (into (into [(doto (label (str (tr context "event-key-values") " · " (format "%.3f s" (double time))))
                                 (ui/add-style! "inspector-field-label"))]
                              (fields "event-key-" (merge definition frame) update-key))))))))

(declare delete-selection! add-ik! add-path!)

(defn- rig-selection-button [context id text kind target icon-kind]
  (doto ^Button (properties/icon-action!
                  (doto (identify! (Button. text) id)
                    (.setMaxWidth Double/MAX_VALUE)
                    (.setTooltip (Tooltip. text))
                    (.setOnAction (ui/event-handler _
                                    (set-selection! context kind target)
                                    (when (= kind :bone) (select-tool! context "move")))))
                  icon-kind)
    (.setWrapText true)))

(defn- update-ik-pose! [context selected changes]
  (pose-change! context
                (fn update-ik-values [d]
                  (if-not (= "animate" (:mode @(:state context)))
                    (data/update-ik d selected changes)
                    (let [time (:time @(:state context))
                          keys (:keys (coll/first-where #(= selected (:ik %)) (:ik-tracks (animation context d))))]
                      (if (contains? changes :softness)
                        (data/set-ik-softness-keyframe d (:id (animation context d)) selected time (:softness changes)
                                                       (interpolation-at (mapv #(assoc % :interpolation (:softness-interpolation %) :curve (:softness-curve %)) keys)
                                                                         time (:interpolation @(:state context))))
                        (data/set-ik-keyframe-values d (:id (animation context d)) selected time changes
                                                     (interpolation-at keys time (:interpolation @(:state context))))))))))

(defn- constraint-length-controls [context doc kind id prefix]
  (let [{:keys [mode time]} @(:state context)
        animated (= "animate" mode)
        animation-id (when animated (:id (animation context doc)))
        constraint (entity (if (= kind :ik) (data/sample-ik doc animation-id time)
                               (data/sample-paths doc animation-id time)) id)]
    (if (= kind :ik)
      (column
        (into [(doto (label (tr context "rig-ik-length-help")) (.setWrapText true))]
              (mapv (fn [property]
                      (doto (identify! (CheckBox. (tr context (str "rig-allow-" (name property)))) (str prefix "-" (name property)))
                        (.setSelected (boolean (get constraint property)))
                        (.setDisable (and (= property :compress) (> (count (:bones constraint)) 1)))
                        (.setOnAction (ui/event-handler event
                                        (update-ik-pose! context id {property (.isSelected ^CheckBox (.getSource event))})))))
                    [:stretch :compress])))
      (let [length-mode (cond
                          (and (= "chain" (:rotate-mode constraint)) (= "length" (:spacing-mode constraint)) (zero? (:spacing constraint))) "fixed"
                          (and (= "chainScale" (:rotate-mode constraint)) (= "proportional" (:spacing-mode constraint)) (= 1.0 (:spacing constraint))) "fit"
                          :else "custom")
            options (cond-> ["fixed" "fit"] (= "custom" length-mode) (conj "custom"))
            labels (mapv #(tr context (str "rig-path-length-" %)) options)]
        (column [(label (tr context "rig-path-length"))
                 (doto (choice (str prefix "-length-mode") labels (nth labels (.indexOf options length-mode))
                               (fn set-path-length-mode [value]
                                 (when-let [changes (case (nth options (.indexOf labels value))
                                                      "fixed" {:rotate-mode "chain" :spacing-mode "length" :spacing 0.0}
                                                      "fit" {:rotate-mode "chainScale" :spacing-mode "proportional" :spacing 1.0}
                                                      nil)]
                                   (setup-change! context #(data/update-path % id changes)))))
                   (.setDisable animated))
                 (doto (label (tr context (if animated "rig-path-length-setup-help" "rig-path-length-short-help")))
                   (.setTooltip (Tooltip. (tr context "rig-path-length-help")))
                   (.setWrapText true))])))))

(defn- rig-navigation [context doc links]
  (coll/into-> links []
    (mapcat (fn [{:keys [kind id bones controls target]}]
              (let [configured (= [kind id] ((juxt :selected-kind :selected) @(:state context)))
                    grid (rig-ui/control-grid controls (:selected @(:state context))
                                              (fn select-rig-controller [bone-id]
                                                (set-selection! context :bone bone-id)
                                                (select-tool! context "move"))
                                              (fn controller-tooltip [index bone-id]
                                                (str (tr context "rig-control-index") " " (inc index) " · " bone-id)))
                    summary (doto (label (str (count bones) " " (tr context "rig-bone-count") " · "
                                              (count controls) " " (tr context "rig-control-count")))
                              (.setTooltip (Tooltip. (coll/join-to-string ", " bones))))]
                (cond-> [(doto (label (tr context "rig-control-picker")) (ui/add-style! "inspector-field-label")) grid summary]
                  (not configured)
                  (conj (rig-selection-button context (str "rig-configure-" (name kind) "-" id)
                                              (tr context (if (= kind :ik) "rig-ik-settings" "rig-path-settings")) kind id :settings))
                  (and target (not= target (:selected @(:state context))))
                  (conj (rig-selection-button context (str "rig-shape-" id) (tr context "rig-path-shape") :slot target :path-shape))
                  (or configured (= kind :ik))
                  (conj (constraint-length-controls context doc kind id (str "rig-" (name kind) "-" id)))))))))

(defn- bone-rig-inspector [context doc bone]
  (let [links (filterv #(or (coll/any? #{(:id bone)} (:controls %))
                            (coll/any? #{(:id bone)} (:bones %))) (rig-links context doc))
        controller (coll/first-where #(coll/any? #{(:id bone)} (:controls %)) links)
        animated (= "animate" (:mode @(:state context)))
        role (if controller
               (str (tr context "rig-control-index") " " (inc (.indexOf ^java.util.List (:controls controller) (:id bone))))
               (tr context (if (pos? (count links)) "rig-driven-role" "rig-fk-role")))]
    (property-section context "property-rig-control" true
                      (into [(doto (identify! (label role) "rig-role") (.setWrapText true) (ui/add-style! "inspector-muted-label"))]
                            (if (pos? (count links))
                              (rig-navigation context doc links)
                              [(row [(doto ^Button (properties/icon-action! (button context "rig-create-ik" "rig-create-ik" #(add-ik! context)) :ik-add)
                                       (.setMaxWidth Double/MAX_VALUE) (HBox/setHgrow Priority/ALWAYS) (.setDisable animated))
                                     (doto ^Button (properties/icon-action! (button context "rig-create-path" "rig-create-path" #(add-path! context)) :path-add)
                                       (.setMaxWidth Double/MAX_VALUE) (HBox/setHgrow Priority/ALWAYS) (.setDisable animated))])])))))

(defn- restore-image-button [context doc slot]
  (doto (button context "restore-image" "restore-image"
                (fn restore-selected-image []
                  (setup-change! context
                                 (fn restore-image-document [document]
                                   (attachments/restore-image document
                                                              (get slot :spine-skin (:active-skin doc "default"))
                                                              (:id slot) (get-in slot [:attachment :name] (:id slot)))))
                  (swap! (:state context) assoc :tool "move" :vertices #{} :vertex 0
                         :weight-bones #{} :weight-picked-bones nil :weight-slot nil :weight-bone nil
                         :inspector-token nil)))
    (.setTooltip (Tooltip. (tr context "restore-image-help")))))

(declare auto-rig!)

(defn- entity-inspector-content [context doc]
  (let [{:keys [selected-kind selected vertex]} @(:state context)
        context (cond-> (assoc context :inspector-selection (select-keys @(:state context) [:mode :animation :selected-kind :selected]))
                  (= :slot selected-kind) (assoc :attachment-edit-slot selected :attachment-edit-key (:preview-attachment-key (selected-slot context doc))))
        field (fn inspector-field [id title value action] (properties/field-row (tr context title) [(number-field id value #(attempt! context (fn [] (action %))))]))]
    (case (when selected selected-kind)
      :event (event-inspector context doc field)
      :physics
      (let [state @(:state context)
            animated (= "animate" (:mode state))
            constraint (entity (data/sample-physics doc (when animated (:id (animation context doc))) (:time state)) selected)
            update-constraint (fn [changes] (setup-change! context #(data/update-physics % selected changes)))
            channel-id (if (= "global" (:physics-scope state)) "" selected)]
        (into [(properties/entity-header :physics
                                         [(doto (text-field "physics-name" selected #(rename-entity! context :physics selected % data/update-physics))
                                            (.setDisable animated))])
               (property-section context "property-constraint-setup" false
                                 [(properties/field-row (tr context "bone")
                                                        [(choice "physics-bone" (mapv :id (:bones doc)) (:bone constraint) #(update-constraint {:bone %}))])
                                  (field "physics-order" "constraint-order" (:order constraint) #(update-constraint {:order (long %)}))])
               (property-section context "property-physics-animation" true
                                 [(properties/field-row (tr context "physics-scope")
                                                        [(choice "physics-scope" ["constraint" "global"] (:physics-scope state "constraint")
                                                                 #(swap! (:state context) assoc :physics-scope % :selected-key nil :selected-keys #{} :inspector-token nil))])
                                  (doto ^Button (properties/icon-action!
                                                  (button context "physics-reset-key" "physics-reset-key"
                                                          #(change! context (fn [d] (let [d (if (pos? (count (:animations d))) d (data/add-animation d {:id "default" :duration 1.0 :tracks []}))]
                                                                                      (data/set-physics-reset-keyframe d (:id (animation context d)) channel-id (:time @(:state context)))))))
                                                  :reset-physics)
                                    (.setMaxWidth Double/MAX_VALUE))])]
              (into [(property-section context "property-physics-solver" false
                                       (mapv (fn [property]
                                               (doto (field (str "physics-" property) property (get constraint (keyword property))
                                                            #(update-constraint {(keyword property) %}))
                                                 (.setDisable animated)))
                                             ["x" "y" "rotate" "scale-x" "scale-y" "shear-x" "shear-y" "limit" "fps"]))]
                    (mapv (fn [property]
                            (column [(field (str "physics-" property) property (get constraint (keyword property))
                                            #(pose-change! context (fn [d]
                                                                     (if (= "animate" (:mode @(:state context)))
                                                                       (let [track (coll/first-where (fn [track] (and (= channel-id (:physics track)) (= property (:property track)))) (:physics-tracks (animation context d)))]
                                                                         (data/set-physics-keyframe d (:id (animation context d)) channel-id property (:time @(:state context)) %
                                                                                                    (interpolation-at (:keys track) (:time @(:state context)) (:interpolation @(:state context)))))
                                                                       (data/update-physics d selected {(keyword property) %})))))
                                     (doto (identify! (CheckBox. (tr context "physics-global")) (str "physics-" property "-global"))
                                       (.setSelected (boolean (get constraint (keyword (str property "-global")))))
                                       (.setDisable animated)
                                       (.setOnAction (ui/event-handler event (update-constraint {(keyword (str property "-global")) (.isSelected ^CheckBox (.getSource event))}))))]))
                          physics/animated-properties))))
      :bone
      (let [bone (entity (:bones doc) selected)
            animated (= "animate" (:mode @(:state context)))
            sampled (entity (if animated
                              (data/sample-pose doc (:id (animation context doc)) (:time @(:state context)))
                              (:bones doc)) selected)
            transform-field (fn transform-field [property]
                              (doto (number-field (str "bone-" property) (get sampled (keyword property) 0.0)
                                                  #(pose-change! context (fn [d] (change-displayed-value (assoc context :state (atom (assoc @(:state context) :coordinate-space "parent"))) d bone property %))))
                                (HBox/setHgrow Priority/ALWAYS)))
            rig-member (coll/any? #(or (coll/any? #{selected} (:controls %)) (coll/any? #{selected} (:bones %))) (rig-links context doc))
            name-field (doto (text-field "bone-name" (:id bone)
                                         #(rename-entity! context :bone selected % data/update-bone))
                         (.setDisable animated))
            delete-button (doto ^Button (properties/icon-button!
                                          (button context "bone-delete" "delete" #(delete-selection! context))
                                          :delete)
                            (ui/add-style! "inspector-icon-danger")
                            (.setDisable animated))
            inherit-recorded (and animated
                                  (coll/any? (fn [track]
                                               (and (= selected (:bone track)) (= "inherit" (:property track))
                                                    (coll/any? #(< (abs (- (double (:time %)) (double (:time @(:state context))))) 1.0e-6) (:keys track))))
                                             (:tracks (animation context (or (get-in @(:state context) [:pending-pose :baseline]) doc)))))]
        (into (if rig-member
                [(properties/entity-header :bone [(doto (label (:id bone)) (.setMinWidth 0.0) (.setMaxWidth Double/MAX_VALUE))
                                                  (properties/icon-group [delete-button])])
                 (property-section context "rig-identity" false [name-field])]
                [(properties/entity-header :bone [name-field (properties/icon-group [delete-button])])])
              (into [(bone-rig-inspector context doc bone)
                     (property-section context "property-transform" true
                                       [(properties/field-row (tr context "position") [(properties/axis-fields [["X" (transform-field "x")] ["Y" (transform-field "y")]])])
                                        (properties/field-row (tr context "rotation") [(transform-field "rotation")])
                                        (properties/field-row (tr context "tool-scale") [(properties/axis-fields [["X" (transform-field "scale-x")] ["Y" (transform-field "scale-y")]])])
                                        (property-section context "property-shear" false
                                                          [(properties/field-row (tr context "property-shear") [(properties/axis-fields [["X" (transform-field "shear-x")] ["Y" (transform-field "shear-y")]])])])
                                        (doto (properties/field-row (tr context "inherit")
                                                                    [(choice "bone-inherit-animation" inherit/modes (get sampled :inherit "normal")
                                                                             (fn inherit-change [value]
                                                                               (pose-change! context #(slots/set-inherit-keyframe % (:id (animation context %)) selected (:time @(:state context)) value))))
                                                                     (properties/key-button!
                                                                       (button context "bone-inherit-key" "key"
                                                                               (fn key-inherit []
                                                                                 (animation-key-change! context
                                                                                                        (fn [d] (slots/set-inherit-keyframe d (:id (animation context d)) selected (:time @(:state context))
                                                                                                                                            (:inherit (entity (data/sample-pose d (:id (animation context d)) (:time @(:state context))) selected) "normal"))))))
                                                                       inherit-recorded nil)])
                                          (.setVisible animated)
                                          (.setManaged animated))])]
                    (when-not animated
                      [(property-section context "property-bone-setup" false
                                         [(properties/field-row (tr context "parent")
                                                                [(choice "parent" (into ["—"] (comp (map :id) (remove #{selected})) (:bones doc))
                                                                         (or (:parent bone) "—")
                                                                         #(setup-change! context (fn [d] (data/update-bone d selected {:parent (when-not (= "—" %) %)}))))])
                                          (properties/field-row (tr context "inherit")
                                                                [(choice "bone-inherit" ["normal" "onlyTranslation" "noRotationOrReflection" "noScale" "noScaleOrReflection"]
                                                                         (get bone :inherit "normal")
                                                                         #(setup-change! context (fn [d] (data/update-bone d selected {:inherit %}))))])
                                          (field "bone-length" "length" (:length bone)
                                                 #(setup-change! context (fn [d] (data/update-bone d selected {:length %}))))])]))))
      :slot
      (cond
        (nil? (:attachment (selected-slot context doc)))
        [(label (tr context "hidden-attachment"))]

        (not (editable-preview-attachment context doc))
        (cond-> [(doto (label (tr context "preview-attachment-readonly")) (.setWrapText true) (ui/add-style! "inspector-muted-label"))]
          (= "linkedmesh" (get-in (selected-slot context doc) [:attachment :type]))
          (conj (doto ^Button (properties/icon-action! (restore-image-button context doc (selected-slot context doc)) :restore-image)
                  (.setMaxWidth Double/MAX_VALUE))))

        :else
        (if (#{"path" "boundingbox" "clipping"} (get-in (selected-slot context doc) [:attachment :type]))
          (if-let [rig (coll/first-where #(= selected (:target %)) (rig-ui/groups doc))]
            [(doto (label (tr context "rig-path-shape-help")) (.setWrapText true) (ui/add-style! "inspector-muted-label"))
             (property-section context "property-rig-control" true
                               (rig-navigation context doc (filterv #(= (:id rig) (:id %)) (rig-links context doc))))
             (property-section context "rig-advanced-path" false
                               (path-inspector context doc (selected-slot context doc) field))]
            (path-inspector context doc (selected-slot context doc) field))
          (let [slot (selected-slot context doc)
                attachment (:attachment slot)
                mesh (contains? #{"mesh" "linkedmesh"} (:type attachment))
                header-icon (case (:type attachment) "mesh" :mesh "linkedmesh" :linkedmesh :region)
                update-attachment (fn update-attachment [changes]
                                    (setup-change! context #(data/update-slot % selected {:attachment (merge attachment changes)})))
                number (fn attachment-number [property]
                         (number-field (str "attachment-" property)
                                       (get attachment (keyword property) (if (#{"scale-x" "scale-y"} property) 1.0 0.0))
                                       #(attempt! context (fn edit-attachment-number [] (update-attachment {(keyword property) %})))))
                pair (fn attachment-pair [title fields]
                       (properties/field-row (tr context title)
                                             [(properties/axis-fields (mapv (fn [[axis property]] [axis (number property)]) fields))]))
                vertex-count (quot (count (:uvs attachment)) 2)]
            (into [(properties/entity-header header-icon
                                             [(text-field "slot-name" (or (second (:selected-attachment @(:state context))) (:id slot))
                                                          #(rename-entity! context :slot selected % data/update-slot))])
                   (properties/field-row (tr context "bone")
                                         [(choice "slot-bone" (mapv :id (:bones doc)) (:bone slot)
                                                  #(setup-change! context (fn [d] (data/update-slot d selected {:bone %}))))])
                   (properties/field-row (tr context "image")
                                         [(text-field "image-path" (:path attachment) #(update-attachment {:path %}))])]
                  (coll/into-> [(when (= "region" (get attachment :type "region"))
                                  [(property-section context "property-transform" true
                                                     [(pair "position" [["X" "x"] ["Y" "y"]])
                                                      (properties/field-row (tr context "rotation") [(number "rotation")])
                                                      (pair "tool-scale" [["X" "scale-x"] ["Y" "scale-y"]])
                                                      (pair "size" [[(tr context "axis-width") "width"] [(tr context "axis-height") "height"]])])])
                                [(property-section context "property-mesh-tools" true
                                                   [(properties/action-grid
                                                      [(doto ^Button (properties/icon-button!
                                                                       (button context "edit-topology" "edit-mesh" #(open-topology! context))
                                                                       :edit-mesh)
                                                         (.setDisable (not mesh)))
                                                       (doto ^Button (properties/icon-button!
                                                                       (doto (button context "smart-mesh" "smart-mesh" #(trace-mesh! context))
                                                                         (.setTooltip (Tooltip. (str (tr context "smart-mesh") " — " (tr context "smart-mesh-help")))))
                                                                       :smart-mesh)
                                                         (.setDisable (not (contains? #{"region" "mesh"} (:type attachment)))))
                                                       (doto ^Button (properties/icon-button!
                                                                       (button context "auto-rig" "auto-rig" #(auto-rig! context))
                                                                       :auto-rig)
                                                         (.setDisable (not (contains? #{"region" "mesh"} (:type attachment)))))
                                                       (if mesh
                                                         (properties/icon-button! (restore-image-button context doc slot) :restore-image)
                                                         (properties/icon-button!
                                                           (button context "make-mesh" "make-mesh"
                                                                   #(do (update-attachment (geometry/region-to-mesh attachment 3 3))
                                                                        (swap! (:state context) assoc :tool "mesh" :vertex 0 :vertices #{} :inspector-token nil)))
                                                           :make-mesh))
                                                       (doto ^Button (properties/icon-button!
                                                                       (button context "open-weights" "weights"
                                                                               #(do (select-tool! context "weights") (swap! (:state context) assoc :rigging-panel :weights :inspector-token nil)))
                                                                       :weights)
                                                         (.setDisable (not mesh)))])])]
                                (when (= "mesh" (:type attachment))
                                  [(property-section context "property-mesh-selection" false
                                                     (into [(doto (label (str (tr context "vertices") ": " vertex-count)) (ui/add-style! "inspector-field-label"))
                                                            (field "vertex-index" "vertex" vertex #(let [index (max 0 (min (dec vertex-count) (long %)))]
                                                                                                     (swap! (:state context) assoc :vertex index :vertices #{index} :inspector-token nil)))
                                                            (doto (label (tr context "mesh-help")) (.setWrapText true) (ui/add-style! "inspector-muted-label"))]
                                                           (mesh-tools context doc slot field)))])] [] cat)))))
      :path
      (let [constraint (entity (data/sample-paths doc (when (= "animate" (:mode @(:state context))) (:id (animation context doc))) (:time @(:state context))) selected)
            update-constraint (fn [changes] (setup-change! context #(data/update-path % selected changes)))]
        (into [(property-section context "property-rig-control" true
                                 (rig-navigation context doc (filterv #(and (= :path (:kind %)) (= selected (:id %))) (rig-links context doc))))
               (doto (label (tr context "rig-path-follow-help")) (.setWrapText true) (ui/add-style! "inspector-muted-label"))
               (property-section context "property-constraint-setup" false
                                 [(properties/entity-header :path
                                                            [(doto (text-field "path-name" selected #(rename-entity! context :path selected % data/update-path))
                                                               (.setDisable (= "animate" (:mode @(:state context)))))])
                                  (properties/field-row (tr context "target-slot")
                                                        [(choice "path-target" (into [] (comp (filter #(= "path" (get-in % [:attachment :type]))) (map :id)) (:slots doc)) (:target constraint) #(update-constraint {:target %}))])
                                  (properties/field-row (tr context "constrained-bones")
                                                        [(text-field "path-bones" (coll/join-to-string ", " (:bones constraint)) #(update-constraint {:bones (into [] (comp (map string/trim) (remove string/blank?)) (string/split % #","))}))])
                                  (field "path-order" "constraint-order" (:order constraint) #(update-constraint {:order (long %)}))
                                  (properties/field-row (tr context "position") [(choice "path-position-mode" ["fixed" "percent"] (:position-mode constraint) #(update-constraint {:position-mode %}))])
                                  (properties/field-row (tr context "spacing") [(choice "path-spacing-mode" ["length" "fixed" "percent" "proportional"] (:spacing-mode constraint) #(update-constraint {:spacing-mode %}))])
                                  (properties/field-row (tr context "rotation") [(choice "path-rotate-mode" ["tangent" "chain" "chainScale"] (:rotate-mode constraint) #(update-constraint {:rotate-mode %}))])
                                  (field "path-rotation" "rotation" (:rotation constraint) #(update-constraint {:rotation %}))])]
              [(property-section context "rig-advanced-follow" false
                                 (mapv (fn [property]
                                         (field (str "path-" property) property (get constraint (keyword property))
                                                #(pose-change! context (fn [d]
                                                                         (if (= "animate" (:mode @(:state context)))
                                                                           (data/set-path-keyframe d (:id (animation context d)) selected property (:time @(:state context)) %
                                                                                                   (interpolation-at (:keys (coll/first-where (fn [track] (and (= selected (:path track)) (= property (:property track)))) (:path-tracks (animation context d))))
                                                                                                                     (:time @(:state context)) (:interpolation @(:state context))))
                                                                           (data/update-path d selected {(keyword property) %}))))))
                                       ["position" "spacing" "mix-rotate" "mix-x" "mix-y"]))]))
      :transform
      (let [constraint (entity (data/sample-transforms doc (when (= "animate" (:mode @(:state context))) (:id (animation context doc)))
                                                       (:time @(:state context))) selected)
            update-constraint (fn [changes] (setup-change! context #(data/update-transform % selected changes)))
            mix-fields ["mix-rotate" "mix-x" "mix-y" "mix-scale-x" "mix-scale-y" "mix-shear-y"]]
        (into [(properties/entity-header :transform
                                         [(doto (text-field "transform-name" selected #(rename-entity! context :transform selected % data/update-transform))
                                            (.setDisable (= "animate" (:mode @(:state context)))))])
               (property-section context "property-constraint-setup" false
                                 [(properties/field-row (tr context "target")
                                                        [(choice "transform-target" (into [] (remove (set (:bones constraint))) (mapv :id (:bones doc))) (:target constraint)
                                                                 #(update-constraint {:target %}))])
                                  (properties/field-row (tr context "constrained-bones")
                                                        [(text-field "transform-bones" (coll/join-to-string ", " (:bones constraint))
                                                                     #(update-constraint {:bones (into [] (comp (map string/trim) (remove string/blank?)) (string/split % #","))}))])
                                  (field "transform-order" "constraint-order" (:order constraint 0) #(update-constraint {:order (long %)}))
                                  (properties/field-row ""
                                                        [(choice "transform-space" ["world" "local"] (if (:local constraint) "local" "world")
                                                                 #(update-constraint {:local (= "local" %)}))
                                                         (choice "transform-mode" ["absolute" "relative"] (if (:relative constraint) "relative" "absolute")
                                                                 #(update-constraint {:relative (= "relative" %)}))])])]
              (into (mapv (fn [property]
                            (field (str "transform-" property) property (get constraint (keyword property) 1.0)
                                   #(pose-change! context (fn [d]
                                                            (if (= "animate" (:mode @(:state context)))
                                                              (data/set-transform-keyframe d (:id (animation context d)) selected property
                                                                                           (:time @(:state context)) %
                                                                                           (interpolation-at (:keys (coll/first-where (fn [track] (and (= selected (:transform track)) (= property (:property track))))
                                                                                                                                      (:transform-tracks (animation context d))))
                                                                                                             (:time @(:state context)) (:interpolation @(:state context))))
                                                              (data/update-transform d selected {(keyword property) %})))))) mix-fields)
                    [(property-section context "property-constraint-offset" false
                                       (mapv (fn [property]
                                               (field (str "transform-offset-" property) property (get constraint (keyword property) 0.0)
                                                      #(update-constraint {(keyword property) %})))
                                             ["rotation" "x" "y" "scale-x" "scale-y" "shear-y"]))])))
      :ik
      (let [ik (entity (if (= "animate" (:mode @(:state context)))
                         (data/sample-ik doc (:id (animation context doc)) (:time @(:state context)))
                         (:ik doc)) selected)
            update-ik (partial update-ik-pose! context selected)]
        [(properties/entity-header :ik
                                   [(doto (text-field "ik-name" selected #(rename-entity! context :ik selected % data/update-ik))
                                      (.setDisable (= "animate" (:mode @(:state context)))))
                                    (properties/icon-group
                                      [(properties/icon-button!
                                         (button context "ik-select-target" "target"
                                                 #(do (set-selection! context :bone (:target ik)) (select-tool! context "move")))
                                         :target)])])
         (property-section context "property-constraint-setup" false
                           [(properties/field-row (tr context "target")
                                                  [(choice "ik-target" (mapv :id (:bones doc)) (:target ik)
                                                           #(setup-change! context (fn [d] (data/update-ik d selected {:target %}))))])
                            (properties/field-row (tr context "constrained-bones")
                                                  [(text-field "ik-bones" (coll/join-to-string ", " (:bones ik))
                                                               #(setup-change! context (fn [d] (data/update-ik d selected {:bones (into [] (comp (map string/trim) (remove string/blank?)) (string/split % #","))}))))])
                            (field "ik-order" "constraint-order" (:order ik 0) #(setup-change! context (fn [d] (data/update-ik d selected {:order (long %)}))))])
         (field "ik-mix" "mix" (:mix ik) #(update-ik {:mix %}))
         (field "ik-softness" "softness" (:softness ik 0.0) #(update-ik {:softness %}))
         (properties/field-row (tr context "ik-bend")
                               [(choice "ik-bend" ["+" "−"] (if (:bend-positive ik) "+" "−")
                                        #(update-ik {:bend-positive (= "+" %)}))])
         (property-section context "property-bone-length" true
                           [(constraint-length-controls context doc :ik selected "ik")])
         (doto (identify! (CheckBox. (tr context "uniform")) "ik-uniform")
           (.setSelected (boolean (:uniform ik)))
           (.setDisable (= "animate" (:mode @(:state context))))
           (.setOnAction (ui/event-handler event
                           (setup-change! context (fn [d] (data/update-ik d selected {:uniform (.isSelected ^CheckBox (.getSource event))}))))))])
      [(doto (label (tr context "select-help")) (ui/add-style! "inspector-muted-label"))])))

(defn- place-draw-order! [context id target after]
  (let [state @(:state context)
        doc (document context)
        order (mapv :id (:slots (sampled-slots context doc)))
        remaining (filterv #(not= id %) order)
        index (.indexOf ^java.util.List remaining target)]
    (when (and (not= id target) (contains? (set order) id) (<= 0 index))
      (let [index (+ index (if after 1 0))
            reordered (into (conj (subvec remaining 0 index) id) (subvec remaining index))]
        (when (not= order reordered)
          (set-selection! context :slot id)
          (swap! (:state context) assoc :tree-selection [[:slot id :draw-order]])
          (if (= "animate" (:mode state))
            (pose-change! context #(slots/set-draw-order-keyframe % (:id (animation context %)) (:time state) reordered))
            (setup-change! context #(slots/reorder-setup-slots % reordered))))))))

(defn- move-draw-order! [context id delta]
  (let [order (mapv :id (:slots (sampled-slots context (document context))))
        index (.indexOf ^java.util.List order id)
        target (+ index delta)]
    (when (and (<= 0 index) (<= 0 target) (< target (count order)))
      (place-draw-order! context id (order target) (pos? delta)))))

(defn- object-inspector [context doc]
  (let [{:keys [selected-kind selected mode time]} @(:state context)
        context (assoc context :inspector-selection (select-keys @(:state context) [:mode :animation :selected-kind :selected]))
        slot (selected-slot context doc)
        attachment-type (get-in slot [:attachment :type])
        controls (if (and slot (= "animate" mode))
                   [(properties/entity-header (case attachment-type "mesh" :mesh "linkedmesh" :linkedmesh "path" :path "clipping" :clipping "boundingbox" :boundingbox :slot)
                                              [(doto (text-field "slot-name" (or (second (:selected-attachment @(:state context))) (:id slot))
                                                                 #(rename-entity! (assoc context :attachment-edit-slot selected) :slot selected % data/update-slot))
                                                 (.setDisable true))])]
                   (entity-inspector-content context doc))
        has-deform (and slot (= "animate" mode)
                        (contains? #{"mesh" "path" "boundingbox" "clipping"} attachment-type)
                        (editable-preview-attachment context doc))
        has-mesh-setup (and slot (= "animate" mode)
                            (contains? #{"region" "mesh"} attachment-type))
        controls (if (or has-deform has-mesh-setup)
                   (let [deform-button (when has-deform
                                         (properties/icon-button!
                                           (button context "edit-deform" "edit-deform"
                                                   (fn edit-deform []
                                                     (swap! (:state context) assoc :tool (if (= "mesh" attachment-type) "mesh" "path") :mesh-mode "modify"
                                                            :property "deform" :playing false :inspector-token nil)
                                                     (when-let [root (:root context)]
                                                       (when-let [tabs (.lookup ^Node root "#skeletal-timeline-tabs")]
                                                         (.select (.getSelectionModel ^TabPane tabs) 0)))))
                                           :edit-deform))
                         setup-actions (when has-mesh-setup
                                         [(doto ^Button (properties/icon-button!
                                                          (doto (button context "edit-topology" "edit-mesh"
                                                                        #(open-mesh-setup! context (:id slot) (:preview-attachment-key slot) open-topology!))
                                                            (.setTooltip (Tooltip. (str (tr context "edit-mesh") " — " (tr context "mesh-topology-help")))))
                                                          :edit-mesh)
                                            (.setDisable (not= "mesh" attachment-type)))
                                          (properties/icon-button!
                                            (doto (button context "setup-remesh" "setup-remesh-short"
                                                          #(open-mesh-setup! context (:id slot) (:preview-attachment-key slot) trace-mesh!))
                                              (.setTooltip (Tooltip. (tr context "setup-remesh"))))
                                            :smart-mesh)
                                          (doto ^Button (properties/icon-button!
                                                          (doto (button context "setup-rebind" "setup-rebind-short"
                                                                        #(open-mesh-setup! context (:id slot) (:preview-attachment-key slot)
                                                                                           (fn open-weights [context] (select-tool! context "weights"))))
                                                            (.setTooltip (Tooltip. (tr context "setup-rebind"))))
                                                          :weights)
                                            (.setDisable (not= "mesh" attachment-type)))])
                         group (properties/icon-group (cond-> []
                                                        deform-button (conj deform-button)
                                                        setup-actions (into setup-actions)))
                         key-deform (when has-deform
                                      (properties/key-button!
                                        (button context "key-deform" "key-deform"
                                                (fn key-deform []
                                                  (attempt! context
                                                            (fn record-deform []
                                                              (swap! (:state context) assoc :property "deform")
                                                              (set-key! context)))))
                                        (coll/any? #(and (= selected (:slot %))
                                                         (coll/any? (fn [key] (< (abs (- (double (:time key)) (double time))) 1.0e-6)) (:keys %)))
                                                   (:deforms (animation context (or (get-in @(:state context) [:pending-pose :baseline]) doc))))
                                        nil))
                         row-controls (cond-> [group (doto (Region.) (HBox/setHgrow Priority/ALWAYS))]
                                        key-deform (conj key-deform))]
                     (cond-> (conj controls (properties/field-row (tr context (if has-deform "mesh-animation" "property-mesh-tools")) row-controls))
                       (and has-deform (= "mesh" attachment-type))
                       (conj (surface-lattice-section context))))
                   controls)
        controls (if slot
                   (into controls (slot-view/management-inspector
                                    {:document doc :animation-id (:id (animation context doc)) :slot-id selected :time time
                                     :pose-change! (fn preview-sequence [f] (pose-change! context f))
                                     :mode mode :sections {:state (:state context) :scope {:selected-kind selected-kind :mode mode} :tr #(tr context %)}
                                     :current-time (fn current-time [] (:time @(:state context))) :tr #(tr context %)
                                     :change! (fn edit-attachment [f]
                                                (if (= "setup" mode) (setup-change! context f) (animation-key-change! context f)))}))
                   controls)
        controls (if (and slot (= "animate" mode) (animation context doc))
                   (into controls
                         (slot-view/inspector {:tree-draw-order true :document doc :key-document (or (get-in @(:state context) [:pending-pose :baseline]) doc) :animation-id (:id (animation context doc))
                                               :slot-id selected :time time :sections {:state (:state context) :scope {:selected-kind selected-kind :mode mode} :tr #(tr context %)}
                                               :current-time (fn current-playhead [] (:time @(:state context))) :tr #(tr context %)
                                               :pose-change! (fn preview-slot-animation [f] (pose-change! context f))
                                               :change! (fn edit-slot-animation [f] (animation-key-change! context f))}))
                   controls)]
    (if-not (and selected (not= "animate" mode) (contains? #{:bone :ik :transform :path :physics} selected-kind))
      controls
      (into controls
            [(property-section context "skin-membership" false
                               [(doto (label (str (tr context "skin-membership") " · " (:active-skin doc "default")))
                                  (ui/add-style! "inspector-muted-label"))
                                (doto (identify! (CheckBox. (tr context "skin-required")) "skin-required")
                                  (.setSelected (skin/required? doc selected-kind selected))
                                  (.setDisable (= "animate" mode))
                                  (.setOnAction
                                    (ui/event-handler event
                                      (let [enabled (.isSelected ^CheckBox (.getSource event))]
                                        (change! context
                                                 (fn [doc]
                                                   (skin/set-required (cond-> doc (nil? (:spine-source doc))
                                                                        (assoc :spine-source (data/export-spine-json doc)))
                                                                      selected-kind selected enabled)))))))
                                (doto (identify! (CheckBox. (tr context "skin-included")) "skin-included")
                                  (.setSelected (skin/included? doc selected-kind selected))
                                  (.setDisable (= "animate" mode))
                                  (.setOnAction
                                    (ui/event-handler event
                                      (let [enabled (.isSelected ^CheckBox (.getSource event))]
                                        (change! context
                                                 (fn [doc]
                                                   (skin/set-included (cond-> doc (nil? (:spine-source doc))
                                                                        (assoc :spine-source (data/export-spine-json doc)))
                                                                      selected-kind selected enabled)))))))])]))))

(defn- tree-attachments [context doc slot]
  (let [text (:spine-source doc)
        source (when text (preview-value context :tree-source text [] #(json/read-str text)))
        active (:active-skin doc "default")
        entries (reduce (fn collect-skin [result skin]
                          (if (or (= "default" (get skin "name")) (= active (get skin "name")))
                            (reduce-kv (fn collect-entry [result name raw]
                                         (assoc result name {:id name :slot (:id slot) :skin (get skin "name")
                                                             :kind :attachment :type (get raw "type" "region")}))
                                       result (get-in skin ["attachments" (:id slot)] {})) result))
                        {} (sort-by #(if (= active (get % "name")) 1 0) (get source "skins" [])))
        attachment (:attachment slot)
        name (get attachment :name (:id slot))
        entries (if attachment (assoc entries name (merge {:kind :attachment :id name :slot (:id slot) :skin active}
                                                          (get entries name) {:type (:type attachment)})) entries)]
    (mapv val (sort-by key entries))))

(defn- select-tree-attachment! [context {:keys [slot id skin]}]
  (let [doc (document context)
        current (entity (:slots (if (= "animate" (:mode @(:state context)))
                                  (sampled-slots context doc) doc)) slot)
        active (and (:attachment current) (= id (get-in current [:attachment :name] slot)))]
    (swap! (:state context) assoc :selected-attachment [slot id skin] :tree-selection nil
           :selected-kind (if active :slot :attachment)
           :selected (if active slot [slot id skin]) :selected-bones #{}
           :selected-slots (if active #{slot} #{}) :inspector-token nil
           :vertex 0 :vertices #{} :mesh-edge nil :mesh-pivot nil :bind-bones nil
           :selected-key nil :selected-keys #{})))

(defn- tree-entry-key [{:keys [kind id slot skin draw-order]}]
  (cond-> [kind (if (= :attachment kind) [slot id skin] id)]
    draw-order (conj :draw-order)))

(defn- sync-tree-selection! [context entries]
  (let [doc (document context)
        visible (:slots (if (= "animate" (:mode @(:state context)))
                          (sampled-slots context doc) doc))
        slots (coll/into-> visible {} (map (juxt :id identity)))
        entries (filterv #(contains? #{:bone :slot :attachment} (:kind %)) entries)]
    (when (and (= :weights (:rigging-panel @(:state context)))
               (not (:binding @(:state context)))
               (= "mesh" (get-in (selected-slot context doc) [:attachment :type]))
               (pos? (count entries)) (coll/every? #(= :bone (:kind %)) entries))
      (select-weight-bones! context (mapv :id entries)))
    (when (pos? (count entries))
      (swap! (:state context) assoc
             :tree-selection (mapv tree-entry-key entries)
             :selected-bones (coll/into-> entries #{} (filter #(= :bone (:kind %))) (map :id))
             :selected-slots (coll/into-> entries #{}
                               (keep (fn selected-slot-id [{:keys [kind id slot]}]
                                       (case kind
                                         :slot id
                                         :attachment (let [current (get slots slot)]
                                                       (when (and (:attachment current)
                                                                  (= id (get-in current [:attachment :name] slot))) slot))
                                         nil))))))))

(defn- inactive-attachment-inspector [context doc]
  (let [[slot name skin] (:selected-attachment @(:state context))]
    (if (= "animate" (:mode @(:state context)))
      [(label (str (tr context "attachment-name") " · " name))
       (label (tr context "create-setup-only"))]
      (slot-view/management-inspector
        {:document doc :slot-id slot :selected-name name :selected-skin skin :mode "setup"
         :tr #(tr context %) :change! (fn edit-tree-attachment [f] (setup-change! context f))}))))

(defn- entity-inspector [context doc]
  (let [state (:state context)
        panel (if (:binding @state) :weights (:rigging-panel @state :properties))
        locked (boolean (:inspector-locked @state))
        content (doto (column
                        (case panel
                          :weights (weights-inspector context doc)
                          :skins (slot-view/skin-inspector
                                   {:document doc :tr #(tr context %) :mode (:mode @state)
                                    :change! (fn edit-skin [f] (change! context f))})
                          (if (= :attachment (:selected-kind @state))
                            (inactive-attachment-inspector context doc)
                            (object-inspector context doc))))
                  (.setMinWidth 0.0))
        lock (doto (identify! (ToggleButton. "") "inspector-lock")
               (.setContentDisplay ContentDisplay/GRAPHIC_ONLY)
               (.setGraphic (properties/icon (if locked :lock-closed :lock-open)))
               (.setSelected locked)
               (.setFocusTraversable false)
               (.setTooltip (Tooltip. (tr context "inspector-lock")))
               (.setAccessibleText (tr context "inspector-lock")))
        more (doto (identify! (MenuButton. "") "inspector-menu")
               (.setContentDisplay ContentDisplay/GRAPHIC_ONLY)
               (.setGraphic (properties/icon :menu-dots))
               (.setFocusTraversable false))
        [panel-icon panel-title] (case panel
                                   :weights [:tab-weights "tool-weights"]
                                   :skins [:tab-skins "skins"]
                                   [:tab-properties "properties"])
        heading (doto (label (tr context panel-title))
                  (.setMinWidth 0.0) (.setMaxWidth Double/MAX_VALUE) (HBox/setHgrow Priority/ALWAYS))
        header (doto (row [(properties/icon panel-icon) heading lock more])
                 (.setMinWidth 0.0)
                 (-> .getStyleClass (.add "inspector-heading")))
        tabs (doto (row (mapv (fn [[id title icon-kind]]
                                (doto (identify! (ToggleButton. (tr context title)) (str "rigging-" (name id)))
                                  (.setGraphic (properties/icon icon-kind))
                                  (.setContentDisplay ContentDisplay/LEFT)
                                  (.setSelected (= panel id))
                                  (.setFocusTraversable false)
                                  (.setMinWidth 0.0)
                                  (.setMaxWidth Double/MAX_VALUE) (HBox/setHgrow Priority/ALWAYS)
                                  (.setOnAction (ui/event-handler _
                                                  (when (not= panel id) (swap! state dissoc :binding))
                                                  (swap! state assoc :rigging-panel id :inspector-token nil)
                                                  (when (and (= panel :weights) (not= id :weights))
                                                    (swap! state assoc :tool "move"))
                                                  (when (= id :weights) (select-tool! context "weights"))))))
                              [[:properties "properties" :tab-properties]
                               [:weights "tool-weights" :tab-weights]
                               [:skins "skins" :tab-skins]]))
               (.setMinWidth 0.0)
               (-> .getStyleClass (.add "inspector-tabs")))
        animated (= "animate" (:mode @state))
        auto-key-on (boolean (:auto-key @state))
        auto-key (doto (identify! (ToggleButton. "") "inspector-auto-key")
                   (.setContentDisplay ContentDisplay/GRAPHIC_ONLY)
                   (.setGraphic (properties/icon (if auto-key-on :auto-key :auto-key-off)))
                   (.setSelected auto-key-on)
                   (.setFocusTraversable false)
                   (.setTooltip (Tooltip. (tr context "auto-key")))
                   (.setAccessibleText (tr context "auto-key"))
                   (.setOnAction (ui/event-handler event
                                   (let [enabled (.isSelected ^ToggleButton (.getSource event))]
                                     (.setGraphic ^ToggleButton (.getSource event) (properties/icon (if enabled :auto-key :auto-key-off)))
                                     (swap! state assoc :auto-key enabled :inspector-token nil)))))
        frame (doto (number-field "inspector-frame" (* (:fps @state 30.0) (:time @state 0.0))
                                  (fn set-inspector-frame [frame]
                                    (let [time (/ (max 0.0 frame) (:fps @state 30.0))]
                                      (swap! state assoc :time time :preview-time time :playing false :inspector-token nil))))
                (ui/add-style! "inspector-compact-number")
                (.setPrefWidth 54.0) (.setMinWidth 42.0) (.setMaxWidth 70.0))
        spacer (doto (Region.) (HBox/setHgrow Priority/ALWAYS))
        clock (doto (properties/card-block
                      [(row [auto-key
                             (doto (label (tr context "auto-key")) (ui/add-style! "inspector-field-label"))
                             spacer
                             (doto (label (tr context "current-frame")) (ui/add-style! "inspector-field-label"))
                             frame])])
                (.setManaged (and animated (= :properties panel)))
                (.setVisible (and animated (= :properties panel))))
        body (doto (column [clock content])
               (.setMinWidth 0.0)
               (ui/add-style! "inspector-body"))
        box (doto (column [header tabs body])
              (.setId "skeletal-inspector-card")
              (.setMinWidth 0.0)
              (-> .getStylesheets (.add (or (when-let [root (:root context)] (ui/user-data root ::inspector-stylesheet))
                                            (str (io/resource "skeletal-animation-inspector.css"))))))]
    (doseq [node [content body box]] (VBox/setVgrow node (if (= :weights panel) Priority/ALWAYS Priority/NEVER)))
    (.setDisable content locked)
    (.setDisable clock locked)
    (.setOnAction lock (ui/event-handler event
                         (let [locked (.isSelected ^ToggleButton (.getSource event))]
                           (.setGraphic ^ToggleButton (.getSource event) (properties/icon (if locked :lock-closed :lock-open)))
                           (swap! state assoc :inspector-locked locked)
                           (.setDisable content locked) (.setDisable clock locked))))
    (doseq [[expanded title] [[false "inspector-collapse"] [true "inspector-expand"]]]
      (let [item (MenuItem. (tr context title))]
        (.setOnAction item
                      (ui/event-handler _
                        (doseq [^Node node (.lookupAll content ".button")
                                :when (and (string/starts-with? (or (.getId node) "") "skeletal-properties-")
                                           (instance? VBox (.getParent node)))]
                          (let [^VBox parent (.getParent node)
                                children (.getChildren parent)]
                            (when (and (= 2 (.size children))
                                       (not= expanded (.isManaged ^Node (.get children 1))))
                              (.fire ^Button node))))))
        (.add (.getItems more) item)))
    [box]))

(defn- tree-expansion-key [value]
  [(:kind value) (or (:group-kind value) (:id value))])

(defn- set-tree-expanded! [^TreeView tree expanded]
  (when-let [root (.getRoot tree)]
    (loop [pending (vec (.getChildren root))]
      (when-let [^TreeItem item (peek pending)]
        (.setExpanded item (boolean expanded))
        (recur (into (pop pending) (.getChildren item)))))
    (.setExpanded root true)))

(defn- bone-descendant? [bones ancestor candidate]
  (let [parents (coll/into-> bones {} (map (juxt :id :parent)))]
    (loop [current candidate]
      (cond
        (nil? current) false
        (= current ancestor) true
        :else (recur (get parents current))))))

(defn- reparent-bone! [context bone-id new-parent]
  (let [doc (document context)
        bone (entity (:bones doc) bone-id)]
    (when (and (= "setup" (:mode @(:state context)))
               bone
               (not= bone-id new-parent)
               (not= (:parent bone) new-parent)
               (or (nil? new-parent)
                   (and (entity (:bones doc) new-parent)
                        (not (bone-descendant? (:bones doc) bone-id new-parent)))))
      (setup-change! context #(data/update-bone % bone-id {:parent new-parent})))))

(defn- move-slot-to-bone! [context slot-id bone-id]
  (let [doc (document context)
        slot (entity (:slots doc) slot-id)]
    (when (and (= "setup" (:mode @(:state context)))
               slot
               (entity (:bones doc) bone-id)
               (not= (:bone slot) bone-id))
      (setup-change! context #(data/update-slot % slot-id {:bone bone-id})))))

(defn- toggle-bone-visibility! [context bone-id]
  (swap! (:state context) update :hidden-bones
         (fn toggle-bone [hidden]
           (let [hidden (or hidden #{})]
             ((if (contains? hidden bone-id) disj conj) hidden bone-id))))
  (when-let [^TreeView tree (:tree context)] (.refresh tree)))

(defn- toggle-slot-visibility! [context slot-id]
  (swap! (:state context) update :hidden-slots
         (fn toggle-slot [hidden]
           (let [hidden (or hidden #{})]
             ((if (contains? hidden slot-id) disj conj) hidden slot-id))))
  (when-let [^TreeView tree (:tree context)] (.refresh tree)))

(defn- toggle-tree-attachment! [context {:keys [slot id]}]
  (let [state @(:state context)
        doc (document context)
        animated (= "animate" (:mode state))
        current (entity (:slots (if animated (sampled-slots context doc) doc)) slot)
        active (and (:attachment current) (= id (get-in current [:attachment :name] slot)))]
    (if animated
      (let [anim (animation context doc)]
        (when anim
          (pose-change! context #(slots/set-keyframe % (:id anim) slot "attachment"
                                                     {:time (:time state 0.0)
                                                      :name (when-not active id)}))))
      (setup-change! context
                     (fn switch-setup-attachment [d]
                       (if active
                         (data/update-slot d slot {:attachment nil})
                         (attachments/select-setup d slot id)))))
    (when-let [^TreeView tree (:tree context)] (.refresh tree))))

(defn- filter-tree! [^TreeItem item query]
  (let [children (filterv #(filter-tree! % query) (vec (.getChildren item)))
        matches (string/includes? (string/lower-case (str (:id (.getValue item)) " " (:label (.getValue item)))) query)]
    (when-not matches (.setAll (.getChildren item) ^java.util.Collection children))
    (when (pos? (count children)) (.setExpanded item true))
    (or matches (pos? (count children)))))

(defn- tree-structure [context doc]
  [(:name doc) (:tree-search @(:state context)) (:tree-filters @(:state context)) (:auto-rigs doc)
   (mapv #(select-keys % [:id :parent]) (:bones doc))
   (mapv #(vector (select-keys % [:id :bone]) (tree-attachments context doc %)) (:slots doc))
   (mapv #(mapv :id (get doc %)) [:ik :transform :path :physics :animations])
   (data/skin-names doc) (mapv :name (events/definitions doc))
   (mapv :id (:slots (sampled-slots context doc)))])

(defn- refresh-tree! [context doc]
  (let [state @(:state context)
        hidden-filters (or (:tree-filters state) #{})
        show-slots (not (contains? hidden-filters :slots))
        show-attachments (and show-slots (not (contains? hidden-filters :attachments)))
        previous (loop [pending (if-let [root (.getRoot ^TreeView (:tree context))] [root] []) result {}]
                   (if-let [^TreeItem item (peek pending)]
                     (recur (into (pop pending) (.getChildren item))
                            (assoc result (tree-expansion-key (.getValue item)) (.isExpanded item)))
                     result))
        items (atom {})
        add-bone (fn add-bone [bone]
                   (let [item (TreeItem. {:kind :bone :id (:id bone)})]
                     (swap! items assoc [:bone (:id bone)] item)
                     (.setExpanded item (get previous (tree-expansion-key (.getValue item)) true))
                     (.addAll (.getChildren item) ^java.util.Collection
                              (into (mapv add-bone (filterv #(= (:id bone) (:parent %)) (:bones doc)))
                                    (when show-slots
                                      (map (fn [slot]
                                             (let [child (TreeItem. {:kind :slot :id (:id slot)})]
                                               (swap! items assoc [:slot (:id slot)] child)
                                               (.setExpanded child (get previous (tree-expansion-key (.getValue child)) true))
                                               (when show-attachments
                                                 (doseq [entry (tree-attachments context doc slot)]
                                                   (let [attachment (TreeItem. entry)]
                                                     (.add (.getChildren child) attachment)
                                                     (swap! items assoc [:attachment [(:id slot) (:id entry) (:skin entry)]] attachment))))
                                               child))
                                           (filterv #(= (:id bone) (:bone %)) (:slots doc))))))
                     item))
        root (TreeItem. {:kind :root :id (or (:name doc) "Skeleton")})
        selected (or (coll/first-where #(= [(:selected-kind state) (:selected state)] (subvec % 0 2))
                                       (:tree-selection state))
                     [(:selected-kind state) (:selected state)])
        constraints-group (TreeItem. {:kind :group :group-kind :constraints :id (tr context "constraints")})]
    (.addAll (.getChildren root) ^java.util.Collection (mapv add-bone (filterv #(nil? (:parent %)) (:bones doc))))
    (doseq [[kind section] [[:ik :ik] [:transform :transform] [:path :path] [:physics :physics]]
            constraint (get doc section)]
      (let [item (TreeItem. {:kind kind :id (:id constraint)})]
        (swap! items assoc [kind (:id constraint)] item)
        (.add (.getChildren constraints-group) item)))
    (doseq [{:keys [id parent slot bones controls target]} (rig-ui/groups doc)]
      (let [item (get @items [:path id])
            host (if parent (get @items [:bone parent]) root)
            driven (TreeItem. {:kind :group :id (str "rig-bones/" id)
                               :label (str (tr context "rig-driven-group") " · " (count bones))})
            advanced (TreeItem. {:kind :group :id (str "rig-data/" id) :label (tr context "rig-path-data")})
            move! (fn move-rig-item [^TreeItem child ^TreeItem destination]
                    (when-let [old-parent (.getParent child)] (.remove (.getChildren old-parent) child))
                    (.add (.getChildren destination) child))]
        (.setValue ^TreeItem item {:kind :path :id id :label (str slot " · " (tr context "rig-path-group"))})
        (.setExpanded ^TreeItem item (get previous (tree-expansion-key (.getValue ^TreeItem item)) true))
        (.setExpanded driven (get previous (tree-expansion-key (.getValue driven)) false))
        (.setExpanded advanced (get previous (tree-expansion-key (.getValue advanced)) false))
        (move! item host)
        (doseq [[index control] (mapv vector (range (count controls)) controls)]
          (when-let [child (get @items [:bone control])]
            (.setValue ^TreeItem child {:kind :bone :id control :label (str (tr context "rig-control-index") " " (inc index))})
            (move! child item)))
        (.add (.getChildren ^TreeItem item) driven)
        (doseq [bone bones]
          (when-let [b (get @items [:bone bone])] (move! b driven)))
        (.add (.getChildren ^TreeItem item) advanced)
        (when-let [child (get @items [:slot target])]
          (.setValue ^TreeItem child {:kind :slot :id target :label (tr context "rig-path-shape")})
          (move! child advanced))))
    (when-not (contains? hidden-filters :constraints)
      (let [n (.size (.getChildren constraints-group))
            title (tr context "constraints")]
        (.setValue constraints-group {:kind :group :group-kind :constraints :id title
                                      :label (if (pos? n) (str title " (" n ")") title)})
        (.setExpanded constraints-group (get previous (tree-expansion-key (.getValue constraints-group)) (pos? n)))
        (.add (.getChildren root) constraints-group)))
    (doseq [[filter-key kind title values]
            [[:draw-order :slot "draw-order" (mapv :id (:slots (sampled-slots context doc)))]
             [:events :event "events" (mapv :name (events/definitions doc))]
             [:animations :animation "animations" (mapv :id (:animations doc))]
             [:skins :skin "skins" (data/skin-names doc)]]
            :when (not (contains? hidden-filters filter-key))]
      (let [group-title (tr context title)
            n (count values)
            group (TreeItem. {:kind :group :group-kind filter-key :id group-title
                              :label (if (pos? n) (str group-title " (" n ")") group-title)})]
        (.setExpanded group (get previous (tree-expansion-key (.getValue group)) false))
        (.addAll (.getChildren group) ^java.util.Collection
                 (mapv (fn [id]
                         (let [item (TreeItem. (cond-> {:kind kind :id id} (= :slot kind) (assoc :draw-order true)))]
                           (swap! items assoc (tree-entry-key (.getValue item)) item)
                           item)) values))
        (.add (.getChildren root) group)))
    (let [query (string/lower-case (string/trim (:tree-search state "")))]
      (when-not (string/blank? query) (filter-tree! root query)))
    (.setExpanded root true)
    (swap! (:state context) assoc :refreshing true)
    (.setRoot ^TreeView (:tree context) root)
    (when-let [item (get @items selected)] (.select (.getSelectionModel ^TreeView (:tree context)) ^TreeItem item))
    (swap! (:state context) assoc :tree-items @items :tree-selection-token nil :refreshing false)))

(defn- single-node-timeline-tracks [context doc]
  (let [bone (selected-bone context doc)
        slot (selected-slot context doc)
        animation (animation context doc)]
    (cond-> (if (= :event (:selected-kind @(:state context)))
              (mapv (fn [definition]
                      {:event (:name definition) :property (str "◆ " (:name definition))
                       :keys (filterv #(= (:name definition) (:name %)) (if animation (events/keyframes doc (:id animation)) []))})
                    (events/definitions doc))
              (mapv (fn [property]
                      {:bone (:id bone) :property property
                       :keys (:keys (coll/first-where #(and (= (:id bone) (:bone %)) (= property (:property %))) (:tracks animation)))})
                    (if (#{:transform :ik :path :physics} (:selected-kind @(:state context))) [] transform-properties)))
      (and bone animation)
      (conj (or (coll/first-where #(= (:id bone) (:bone %)) (inherit/document-tracks doc (:id animation)))
                {:inherit (:id bone) :bone (:id bone) :property "inherit" :keys []}))
      (= :physics (:selected-kind @(:state context)))
      (into (mapv (fn [property]
                    (let [id (if (= "global" (:physics-scope @(:state context))) "" (:selected @(:state context)))]
                      {:physics id :property property
                       :keys (:keys (coll/first-where #(and (= id (:physics %)) (= property (:property %))) (:physics-tracks animation)))}))
                  (conj physics/animated-properties "reset")))
      (= :path (:selected-kind @(:state context)))
      (into (mapv (fn [property]
                    {:path (:selected @(:state context)) :property property
                     :keys (:keys (coll/first-where #(and (= (:selected @(:state context)) (:path %)) (= property (:property %))) (:path-tracks animation)))})
                  ["position" "spacing" "mix-rotate" "mix-x" "mix-y"]))
      (= :transform (:selected-kind @(:state context)))
      (into (mapv (fn [property]
                    {:transform (:selected @(:state context)) :property property
                     :keys (:keys (coll/first-where #(and (= (:selected @(:state context)) (:transform %)) (= property (:property %)))
                                                    (:transform-tracks animation)))})
                  ["mix-rotate" "mix-x" "mix-y" "mix-scale-x" "mix-scale-y" "mix-shear-y"]))
      (#{"mesh" "path" "boundingbox" "clipping"} (get-in slot [:attachment :type]))
      (as-> tracks
            ;; Put the selected attachment's FFD lane before its parent bone
            ;; channels so it remains visible in a compact timeline.
            (into [(assoc (slots/deform-track doc (:id animation) (:id slot) (:time @(:state context))) :property "deform")] tracks))
      (and slot animation)
      (as-> tracks
            (into tracks (conj (mapv #(assoc % :slot-animation true) (slots/tracks doc (:id animation) (:id slot)))
                               (assoc (slots/draw-order-track doc (:id animation)) :property "drawOrder")))
        (into tracks (coll/into-> (:sequence-tracks (entity (:animations (slots/materialize-tracks doc)) (:id animation))) []
                       (filter #(= (:id slot) (:slot %)))
                       (map #(assoc % :property (str "sequence · " (:skin %) "/" (:attachment %)))))))
      (= :ik (:selected-kind @(:state context)))
      (into (mapv (fn [property]
                    {:ik (:selected @(:state context)) :property property
                     :keys (cond->> (:keys (coll/first-where #(= (:selected @(:state context)) (:ik %)) (:ik-tracks animation)))
                             (= "IK softness" property)
                             (mapv #(assoc % :value (:softness % 0.0) :interpolation (:softness-interpolation % "linear") :curve (:softness-curve %))))})
                  ["IK mix" "IK softness"])))))

(defn- timeline-tracks [context doc]
  (let [state @(:state context)
        token [doc (:preview-attachment-key (selected-slot context doc)) (select-keys state [:animation :selected-kind :selected :selected-bones :selected-slots :physics-scope :graph-lock :graph-locked-channels :graph-locked-selection :graph-hidden-properties])]
        cached (::timeline-cache state)]
    (if (= token (:token cached))
      (:tracks cached)
      (let [tracks (cond
                     (:graph-lock state)
                     (let [locked-state (merge state (:graph-locked-selection state))]
                       (if (navigation/single-node? locked-state)
                         (single-node-timeline-tracks (assoc context :state (atom locked-state)) doc)
                         (navigation/all-tracks doc (:id (animation context doc)))))
                     (navigation/single-node? state) (single-node-timeline-tracks context doc)
                     :else (navigation/all-tracks doc (:id (animation context doc))))
            tracks (filterv #(not (contains? (:graph-hidden-properties state) (:property %))) tracks)]
        (swap! (:state context) assoc ::timeline-cache {:token token :tracks tracks})
        tracks))))

(defn- track-title [context track]
  (let [property (:property track)
        label (if (contains? #{"x" "y" "rotation" "scale-x" "scale-y" "shear-x" "shear-y"} property)
                (tr context (str "curve-" property)) property)]
    (cond
      (:deform-target track) (str (:slot track) " · " (:skin track) "/" (:attachment track) " · " (tr context "deform"))
      (:inherit track) (str (:bone track) " · " (tr context "inherit"))
      (:channel-id track) (str (:owner track) " · " label)
      :else label)))

(defn- transport! [context command]
  (if (and (= :play command) (= "setup" (:mode @(:state context))) (= "mesh" (:tool @(:state context))))
    (swap! (:state context) assoc :tool "move" :vertices #{} :mesh-edge nil :inspector-token nil)
    (if (:binding @(:state context))
      (when (= :play command) (finish-binding! context))
      (when-let [clip (animation context (document context))]
        (let [times (coll/into-> (timeline-tracks context (document context)) [] (mapcat :keys) (map :time))]
          (swap! (:state context) navigation/transport-state command (:duration clip) times))))))

(defn- install-transport-shortcuts! [context]
  (navigation/install-shortcuts! (:root context) (fn transport-command [command] (transport! context command))))

(defn- timeline-x [context time]
  (+ 180.0 (:timeline-pan @(:state context)) (* time 120.0 (:timeline-zoom @(:state context)))))

(defn- timeline-time [context x]
  (let [state @(:state context)
        duration (or (:duration (animation context (document context))) 1.0)
        value (/ (- x 180.0 (:timeline-pan state)) (* 120.0 (:timeline-zoom state)))
        fps (double (:fps state))]
    (max 0.0 (min duration (/ (Math/round (* fps value)) fps)))))

(defn- key-ref [track key]
  (cond-> {:type (cond (:inherit track) :inherit (:deform-target track) :attachment-deform (:sequence track) :sequence (:slot-animation track) :slot (:draw-order track) :draw-order (:event track) :event (:physics track) :physics (:transform track) :transform (:path track) :path (:ik track) :ik (:slot track) :deform :else :bone)
           :id (or (:inherit track) (:deform-target track) (:sequence track) (:draw-order track) (:event track) (:physics track) (:transform track) (:path track) (:ik track) (:slot track) (:bone track)) :time (double (:time key))}
    (or (:slot-animation track) (not (or (:inherit track) (:sequence track) (:draw-order track) (:event track) (:ik track) (:slot track)))) (assoc :property (:property track))))

(defn- selected-key-refs [context doc]
  (if-let [animation (animation context doc)]
    (let [valid (set (timeline/all-key-refs doc (:id animation)))]
      (filterv valid (:selected-keys @(:state context))))
    []))

(defn- copy-keys! [context]
  (attempt! context
            #(let [doc (document context) refs (selected-key-refs context doc)]
               (when (pos? (count refs))
                 (swap! (:state context) assoc :key-clipboard (timeline/copy-keys doc (:id (animation context doc)) refs))))))

(defn- paste-keys! [context]
  (when-let [clipboard (:key-clipboard @(:state context))]
    (change! context #(timeline/paste-keys % (:id (animation context %)) clipboard (:time @(:state context)) {}))))

(defn- batch-keys! [context operation remap-time]
  (attempt! context
            #(let [doc (baseline-document context) refs (selected-key-refs context doc)]
               (when (pos? (count refs))
                 (let [updated (operation doc (:id (animation context doc)) refs)
                       valid (set (timeline/all-key-refs updated (:id (animation context doc))))
                       selected (if remap-time (into #{} (comp (map (fn [ref] (update ref :time remap-time))) (filter valid)) refs) #{})]
                   (commit! context updated)
                   (swap! (:state context) assoc :selected-keys selected :selected-key nil))))))

(defn- cached-waveforms [context doc animation-id]
  (when-let [cache (:waveform-cache context)]
    (let [token [doc animation-id]]
      (if (= token (:token @cache))
        (:waveforms @cache)
        (let [wfs (or (audio/animation-waveforms (:project-root context) doc animation-id 96) [])]
          (reset! cache {:token token :waveforms wfs})
          wfs)))))

(defn- draw-timeline! [context]
  (let [^Canvas canvas (:timeline context) gc (.getGraphicsContext2D canvas)
        width (.getWidth canvas) height (.getHeight canvas)
        doc (baseline-document context) state @(:state context)
        tracks (timeline-tracks context doc)]
    (.setFill gc (Color/web "#242424")) (.fillRect gc 0.0 0.0 width height)
    (.setFill gc (Color/web "#454649")) (.fillRect gc 0.0 0.0 width 28.0)
    (.setFont gc (Font/font 12.0))
    (doseq [[index title] [[0 (:id (animation context doc))] [1 (if (navigation/single-node? state) (:selected state) (tr context "all-nodes"))]]]
      (.setFill gc (Color/web "#587377")) (.fillRect gc 0.0 (+ 28.0 (* index 24.0)) 180.0 24.0)
      (.setFill gc (Color/web "#e1e6e6")) (.fillText gc (str title) (+ 8.0 (* index 10.0)) (+ 44.0 (* index 24.0)) 162.0))
    (doseq [[index track] (coll/into-> tracks [] (map-indexed vector))]
      (let [y (+ 76.0 (* 23.0 index)) center (+ y 11.0)
            color (Color/web (case (:property track) "rotation" "#80db38" "x" "#dc7373" "y" "#83c97f" "#91b4c8"))]
        (.setFill gc (Color/web (if (even? index) "#343434" "#383838"))) (.fillRect gc 0.0 y 180.0 23.0)
        (.setFill gc (Color/web "#c8c8c8")) (.fillText gc (track-title context track) 24.0 (+ y 16.0) 150.0)
        (.save gc) (.beginPath gc) (.rect gc 180.0 28.0 (max 0.0 (- width 180.0)) (- height 28.0)) (.clip gc)
        (doseq [[left right] (partitionv 2 1 (:keys track))
                :when (and (number? (:value left)) (number? (:value right)) (not= (:value left) (:value right)))
                :let [x0 (timeline-x context (:time left)) x1 (timeline-x context (:time right))]]
          (.setStroke gc color) (.setLineWidth gc 1.0)
          (.setLineDashes gc (double-array (if (= "stepped" (:interpolation left)) [2.0 3.0] [])))
          (.beginPath gc) (.moveTo gc x0 center)
          (if (= "bezier" (:interpolation left))
            (.bezierCurveTo gc (+ x0 (* 0.33 (- x1 x0))) (- center 5.0) (- x1 (* 0.33 (- x1 x0))) (+ center 5.0) x1 center)
            (.lineTo gc x1 center))
          (.stroke gc))
        (.setLineDashes gc (double-array []))
        (doseq [key (:keys track) :let [x (timeline-x context (:time key))]]
          (.setFill gc (if (contains? (:selected-keys state) (key-ref track key)) (Color/web "#bbefea") color))
          (.fillRect gc (- x 2.0) (+ y 3.0) 4.0 17.0))
        (.restore gc)))
    (let [fps (double (:fps state 60.0))
          step (max 1.0 (Math/pow 10.0 (Math/ceil (Math/log10 (/ (* fps 70.0) (* 120.0 (:timeline-zoom state)))))))
          start (Math/floor (/ (* fps (/ (- (:timeline-pan state)) (* 120.0 (:timeline-zoom state)))) step))]
      (doseq [frame (range (* start step) (+ (* start step) (* fps (/ width (* 120.0 (:timeline-zoom state)))) step) step)
              :let [x (timeline-x context (/ frame fps))] :when (<= 180.0 x width)]
        (.setStroke gc (Color/web "#343434")) (.strokeLine gc x 28.0 x height)
        (.setFill gc (Color/web "#aeb3b8")) (.fillText gc (str (long frame)) (+ x 3.0) 13.0)))
    (let [times (coll/into-> tracks #{} (mapcat #(mapv :time (:keys %))))]
      (doseq [time times :let [x (timeline-x context time)] :when (<= 180.0 x width)]
        (.setFill gc (Color/web "#e68e55"))
        (.fillPolygon gc (double-array [x (+ x 4.0) x (- x 4.0)]) (double-array [19.0 23.0 27.0 23.0]) 4)))
    (when-let [wfs (coll/not-empty (cached-waveforms context doc (:id (animation context doc))))]
      (when (> height 110.0)
        (let [lane-h 30.0
              lane-y (- height lane-h)
              mid-y (+ lane-y (/ lane-h 2.0))]
          (.setFill gc (Color/web "#2b3235")) (.fillRect gc 0.0 lane-y width lane-h)
          (.setFill gc (Color/web "#8fc9be")) (.fillText gc (tr context "audio-waveform") 14.0 (+ lane-y 19.0) 158.0)
          (.save gc) (.beginPath gc) (.rect gc 180.0 lane-y (max 0.0 (- width 180.0)) lane-h) (.clip gc)
          (.setStroke gc (Color/web "#55c7b2")) (.setLineWidth gc 1.2)
          (doseq [{:keys [time duration peaks]} wfs
                  :let [n (count peaks)]
                  :when (and (pos? n) (pos? (double duration)))]
            (let [x0 (double (timeline-x context time))
                  x1 (double (timeline-x context (+ (double time) (double duration))))
                  span (max 1.0 (- x1 x0))]
              (dotimes [i n]
                (let [bx (+ x0 (* span (/ (+ (double i) 0.5) (double n))))
                      amp (double (nth peaks i))
                      half-h (max 1.0 (* amp (- (/ lane-h 2.0) 3.0)))]
                  (when (<= 180.0 bx width)
                    (.strokeLine gc bx (- mid-y half-h) bx (+ mid-y half-h)))))))
          (.restore gc))))
    (when (:loop-range-enabled state)
      (let [clip-dur (double (or (:duration (animation context doc)) 1.0))
            in-t (max 0.0 (min clip-dur (double (:loop-start state 0.0))))
            out-t (max (+ in-t 0.001) (min clip-dur (double (:loop-end state clip-dur))))
            x0 (max 180.0 (double (timeline-x context in-t)))
            x1 (min width (double (timeline-x context out-t)))]
        (when (> x1 x0)
          (.setFill gc (Color/rgb 75 205 185 0.14))
          (.fillRect gc x0 28.0 (- x1 x0) (max 0.0 (- height 28.0)))
          (.setStroke gc (Color/web "#5dd9c1"))
          (.setLineWidth gc 1.5)
          (.strokeLine gc x0 0.0 x0 height)
          (.strokeLine gc x1 0.0 x1 height))))
    (let [x (timeline-x context (:time state))]
      (when (<= 180.0 x width)
        (.setStroke gc (Color/web "#76d7d4")) (.setLineWidth gc 1.0) (.strokeLine gc x 0.0 x height)))
    (when-let [{[x0 y0] :start [x1 y1] :current} (:key-selection-box state)]
      (.setStroke gc (Color/web "#76d7d4"))
      (.strokeRect gc (min x0 x1) (min y0 y1) (abs (- x1 x0)) (abs (- y1 y0))))
    (.setStroke gc (Color/web "#50545a")) (.strokeLine gc 180.0 0.0 180.0 height)))

(defn- delete-selection! [context]
  (let [{:keys [selected-kind selected selected-bones selected-slots
                selected-attachment tree-selection mode]} @(:state context)
        tree-selection (or tree-selection (when selected-attachment [[:attachment selected-attachment]]))]
    (when (and selected (not= "animate" mode))
      (when (change! context
                     (fn delete-selected-objects [doc]
                       (let [bone-ids (if tree-selection
                                        (coll/into-> tree-selection #{} (filter #(= :bone (first %))) (map second))
                                        (cond-> (or selected-bones #{}) (= :bone selected-kind) (conj selected)))
                             slot-ids (if tree-selection
                                        (coll/into-> tree-selection #{} (filter #(= :slot (first %))) (map second))
                                        (cond-> (or selected-slots #{}) (= :slot selected-kind) (conj selected)))
                             children (coll/into-> tree-selection []
                                        (filter #(= :attachment (first %)))
                                        (map (fn attachment-key [[_ [slot name skin]]] [skin slot name])))
                             doc (if (pos? (count children)) (attachments/remove-entries doc children) doc)
                             doc (reduce (fn delete-bone [doc id]
                                           (if (entity (:bones doc) id) (data/remove-bone doc id) doc))
                                         doc (sort bone-ids))
                             doc (reduce (fn delete-slot [doc id]
                                           (if (entity (:slots doc) id) (data/remove-slot doc id) doc))
                                         doc (sort slot-ids))]
                         (case selected-kind
                           :ik (data/remove-ik doc selected)
                           :transform (data/remove-transform doc selected)
                           :path (data/remove-path doc selected)
                           :physics (data/remove-physics doc selected)
                           :event (events/remove-definition doc selected)
                           doc))))
        (if (and (= 1 (count tree-selection)) (= :attachment (ffirst tree-selection)))
          (set-selection! context :slot (first (second (first tree-selection))))
          (set-selection! context nil nil))))))

(defn- nearest-vertex [context doc x y]
  (when-let [slot (selected-slot context doc)]
    (when (and (editable-preview-attachment context doc) (#{"mesh" "path" "boundingbox" "clipping"} (get-in slot [:attachment :type])))
      (let [points (partitionv 2 (attachment-points context doc slot (:transforms (evaluated-pose context doc))))
            nearest (first (sort-by second
                                    (mapv (fn [i xy]
                                            (let [[px py] (screen context xy)]
                                              [i (Math/hypot (- x px) (- y py))]))
                                          (range (count points)) points)))]
        (when (and nearest (< (double (second nearest)) 14.0)) (first nearest))))))

(defn- nearest-mesh-edge [context doc x y]
  (when-let [slot (selected-slot context doc)]
    (when (= "mesh" (get-in slot [:attachment :type]))
      (let [points (mapv #(screen context %) (partitionv 2 (attachment-points context doc slot (:transforms (evaluated-pose context doc)))))
            edges (coll/into-> (partitionv 3 (get-in slot [:attachment :triangles])) #{}
                    (mapcat (fn [[a b c]] [(vec (sort [a b])) (vec (sort [b c])) (vec (sort [c a]))])))
            hit (reduce (fn closest-edge [best [a b :as edge]]
                          (let [[ax ay] (points a) [bx by] (points b)
                                dx (- bx ax) dy (- by ay) length (+ (* dx dx) (* dy dy))
                                t (if (pos? length) (max 0.0 (min 1.0 (/ (+ (* (- x ax) dx) (* (- y ay) dy)) length))) 0.0)
                                distance (Math/hypot (- x (+ ax (* t dx))) (- y (+ ay (* t dy))))]
                            (if (< distance (:distance best 7.0)) {:edge edge :distance distance} best))) nil (sort edges))]
        (:edge hit)))))

(defn- drag-bone [context doc bone tool start target]
  (let [transforms (:transforms (evaluated-pose context doc))
        parent (get transforms (:parent bone) [1.0 0.0 0.0 1.0 0.0 0.0])
        axis (:axis (:drag @(:state context)))
        direction (when (some? axis) (nth (tools/axes bone transforms (:coordinate-space @(:state context) "parent") tool) axis))
        target (if (and direction (= "move" tool))
                 (let [delta (mapv - target start)
                       distance (reduce + (mapv * delta direction))]
                   (mapv + start (mapv #(* distance %) direction)))
                 target)
        p0 (inverse-point parent start)
        p1 (inverse-point parent target)
        sampled (entity (if (= "animate" (:mode @(:state context)))
                          (data/sample-pose doc (:id (animation context doc)) (:time @(:state context)))
                          (:bones doc)) (:id bone))]
    (when (and p0 p1)
      (case tool
        "rotate"
        (let [world-space (= "world" (:coordinate-space @(:state context)))
              origin (if world-space (subvec (get transforms (:id bone)) 4 6) [(:x sampled) (:y sampled)])
              [x0 y0] (mapv - (if world-space start p0) origin)
              [x1 y1] (mapv - (if world-space target p1) origin)
              angle0 (Math/atan2 y0 x0)
              angle1 (Math/atan2 y1 x1)
              initial (if world-space (:rotation (tools/displayed-transform sampled transforms "world")) (:rotation sampled))
              rotation (+ initial (or (get-in @(:state context) [:drag :rotation-delta])
                                      (Math/toDegrees (Math/atan2 (Math/sin (- angle1 angle0)) (Math/cos (- angle1 angle0))))))
              rotation (if (or world-space (= "setup" (:mode @(:state context)))) (mod rotation 360.0) rotation)
              rotation (if (:snap-rotation @(:state context)) (* 15.0 (Math/round (/ rotation 15.0))) rotation)]
          (if world-space
            (change-displayed-value (assoc context :state (atom (assoc @(:state context) :selected-bones #{} :selected-slots #{}))) doc bone "rotation" rotation)
            (change-bone-value context doc (:id bone) "rotation" rotation)))
        "shear"
        (let [origin [(:x sampled) (:y sampled)]
              [x0 y0] (mapv - p0 origin)
              [x1 y1] (mapv - p1 origin)
              delta (Math/toDegrees (- (Math/atan2 y1 x1) (Math/atan2 y0 x0)))
              property (if (= 0 axis) "shear-x" "shear-y")]
          (change-bone-value context doc (:id bone) property (+ (get sampled (keyword property) 0.0) delta)))
        "scale"
        (let [d0 (Math/hypot (- (first p0) (:x sampled)) (- (second p0) (:y sampled)))
              d1 (Math/hypot (- (first p1) (:x sampled)) (- (second p1) (:y sampled)))
              ratio (if direction
                      (let [origin (subvec (get transforms (:id bone)) 4 6)
                            before (reduce + (mapv * (mapv - start origin) direction))
                            after (reduce + (mapv * (mapv - target origin) direction))]
                        (if (> (abs before) 1.0e-8) (/ after before) 1.0))
                      (/ d1 (max 1.0 d0)))]
          (cond-> doc
            (not= 1 axis) (#(change-bone-value context % (:id bone) "scale-x" (* (:scale-x sampled) ratio)))
            (not= 0 axis) (#(change-bone-value context % (:id bone) "scale-y" (* (:scale-y sampled) ratio)))))
        (let [[dx dy] (mapv - p1 p0)
              x (+ (:x sampled) dx) y (+ (:y sampled) dy)]
          (if (= "setup" (:mode @(:state context)))
            (data/update-bone doc (:id bone) {:x x :y y})
            (-> (change-bone-value context doc (:id bone) "x" x)
                (#(change-bone-value context % (:id bone) "y" y)))))))))

(defn- ik-child-target [context doc bone]
  (let [state @(:state context)
        active (get-in (skin/activation doc) [:constraints :ik])
        ik (if (= "animate" (:mode state))
             (data/sample-ik doc (:id (animation context doc)) (:time state))
             (:ik doc))]
    (when-let [constraint (coll/first-where
                            #(and (= (:id bone) (peek (:bones %)))
                                  (contains? active (:id %)) (pos? (:mix % 1.0)))
                            (rseq (vec (sort-by :order ik))))]
      (entity (:bones doc) (:target constraint)))))

(defn- drag-ik-child [context doc bone target-bone start target]
  (if (contains? (:locked-bones @(:state context) #{}) (:id target-bone))
    doc
    (let [state @(:state context)
          axis (get-in state [:drag :axis])
          direction (when (some? axis)
                      (nth (tools/axes bone (:transforms (evaluated-pose context doc))
                                       (:coordinate-space state "parent") "move") axis))
          target (if direction
                   (let [distance (reduce + (mapv * (mapv - target start) direction))]
                     (mapv + start (mapv #(* distance %) direction))) target)
          context (assoc context :state (atom (update state :drag dissoc :axis)))]
      (drag-bone context doc target-bone "move" start target))))

(defn- drag-pose-chain [context doc bone target]
  (let [state @(:state context)
        selected (:selected-bones state)
        automatic (<= (count selected) 1)
        sampled (pose context doc)
        by-id (coll/into-> sampled {} (map (juxt :id identity)))
        children (frequencies (mapv :parent sampled))
        locked (:locked-bones state #{})
        chain (loop [id (:id bone) chain []]
                (let [current (get by-id id)]
                  (if (and current (not (contains? locked id))
                           (if automatic
                             (or (= id (:id bone))
                                 (and (pos? (:length current 0.0)) (= 1 (get children id 0))))
                             (contains? selected id)))
                    (recur (:parent current) (conj chain id))
                    (vec (rseq chain)))))
        members (set chain)]
    (when (> (count chain) 1)
      (let [solved (geometry/solve-pose-chain sampled chain target)]
        (reduce (fn apply-chain-rotation [result solved-bone]
                  (if (and (contains? members (:id solved-bone))
                           (> (abs (- (:rotation solved-bone) (:rotation (get by-id (:id solved-bone))))) 1.0e-8))
                    (change-bone-value context result (:id solved-bone) "rotation" (:rotation solved-bone))
                    result)) doc solved)))))

(defn- create-bone-drag [context doc parent start target id]
  (when-not (= "setup" (:mode @(:state context)))
    (throw (ex-info (tr context "create-setup-only") {})))
  (let [transforms (data/world-transforms (:bones doc))
        matrix (get transforms (:id parent) geometry/identity-transform)
        origin (inverse-point matrix start)
        end (inverse-point matrix target)]
    (when-not (and origin end) (throw (ex-info (tr context "singular-bone") {})))
    (let [[dx dy] (mapv - end origin)]
      (data/add-bone doc {:id id :parent (:id parent) :x (first origin) :y (second origin)
                          :rotation (Math/toDegrees (Math/atan2 dy dx)) :length (Math/hypot dx dy)}))))

(defn- creation-bone-at [context doc x y]
  (bone-at context doc (:bones doc) (data/world-transforms (:bones doc)) x y))

(defn- finish-ik! [context hit position]
  (attempt! context
            (fn finish-ik []
              (let [{:keys [document bones]} (:ik-pick @(:state context))
                    current (baseline-document context)]
                (when-not (and (= "setup" (:mode @(:state context))) (= document current) (pos? (count bones)))
                  (throw (ex-info (tr context "ik-selection-changed") {})))
                (let [constrained (set bones)
                      existing (when-not (contains? constrained hit) hit)
                      worlds (data/world-transforms (:bones current))
                      tip-bone (when (contains? constrained hit) (entity (:bones current) hit))
                      position (if tip-bone (point (get worlds hit) [(:length tip-bone) 0.0]) position)
                      root (coll/first-where #(nil? (:parent %)) (:bones current))
                      target (or existing (unique-id (:bones current) "ik_target"))
                      xy (when-not existing (geometry/inverse-transform-point (get worlds (:id root)) position))
                      id (unique-id (:ik current) "ik")
                      child (entity (:bones current) (last bones))
                      updated (cond-> current
                                (nil? existing) (data/add-bone {:id target :parent (:id root) :x (first xy) :y (second xy) :length 0.0}))
                      updated (data/add-ik updated {:id id :bones bones :target target :mix 1.0
                                                    :bend-positive (not (neg? (Math/sin (Math/toRadians (:rotation child)))))})]
                  ;; Verify solver compatibility before the one undoable commit.
                  (data/evaluate-pose-with-slots updated nil 0.0 slots/sample-slots)
                  (commit! context updated)
                  (swap! (:state context) dissoc :ik-pick)
                  (set-selection! context :bone target)
                  (swap! (:state context) assoc :tool "move" :last-created-ik id)
                  id)))))

(defn- ik-events! [context]
  (let [^Canvas canvas (:canvas context) ^Node tree (:tree context) ^Node root (:root context)
        state (:state context)]
    (doseq [[^Node node type handler] (ui/user-data canvas ::ik-handlers)]
      (.removeEventFilter node type ^javafx.event.EventHandler handler))
    (let [pressed (ui/event-handler event
                    (when (and (:ik-pick @state) (= MouseButton/PRIMARY (.getButton ^MouseEvent event)))
                      (.consume ^MouseEvent event)
                      (.requestFocus canvas)
                      (let [doc (document context) x (.getX ^MouseEvent event) y (.getY ^MouseEvent event)]
                        (finish-ik! context (creation-bone-at context doc x y) (world context x y)))))
          tree-pressed (ui/event-handler event
                         (when (and (:ik-pick @state) (= MouseButton/PRIMARY (.getButton ^MouseEvent event)))
                           (.consume ^MouseEvent event)
                           (loop [node (.getTarget ^MouseEvent event)]
                             (when (instance? Node node)
                               (if (instance? javafx.scene.control.TreeCell node)
                                 (let [{:keys [kind id]} (.getItem ^javafx.scene.control.TreeCell node)]
                                   (when (= :bone kind) (finish-ik! context id nil)))
                                 (recur (.getParent ^Node node)))))))
          cancelled (ui/event-handler event
                      (when (and (:ik-pick @state) (= KeyCode/ESCAPE (.getCode ^javafx.scene.input.KeyEvent event)))
                        (.consume ^javafx.scene.input.KeyEvent event)
                        (swap! state dissoc :ik-pick)
                        (message! context "")))
          handlers (cond-> [[canvas MouseEvent/MOUSE_PRESSED pressed]]
                     tree (conj [tree MouseEvent/MOUSE_PRESSED tree-pressed])
                     root (conj [root javafx.scene.input.KeyEvent/KEY_PRESSED cancelled]))]
      (doseq [[^Node node type handler] handlers] (.addEventFilter node type handler))
      (ui/user-data! canvas ::ik-handlers handlers))))

(defn- creation-document [context {:keys [document bone world create-id recreate slots]} target]
  (let [affected-slots (if recreate
                         (filterv #(= (:id bone) (:bone %)) (:slots document))
                         (mapv #(entity (:slots document) %) slots))
        source-skins (when (and (pos? (count affected-slots)) (:spine-source document))
                       (get (json/read-str (:spine-source document)) "skins"))]
    ;; Preserved alternate skins need their own geometry and deform migration.
    ;; Refuse before authoring rather than silently moving hidden attachments.
    (doseq [slot affected-slots
            skin source-skins
            [name _] (get-in skin ["attachments" (:id slot)])]
      (when (not= [(get slot :spine-skin "default") (get-in slot [:attachment :name] (:id slot))]
                  [(get skin "name") name])
        (throw (ex-info (tr context "create-alternate-attachments") {:slot (:id slot)}))))
    (let [parent (if recreate (entity (:bones document) (:parent bone)) bone)
          generated (create-bone-drag context document parent world target create-id)]
      (if recreate
        (let [new-bone (entity (:bones generated) create-id)
              old-world (data/world-transforms (:bones document))
              desired (get (data/world-transforms (:bones generated)) create-id)
              replacement (assoc (constraints/compensate-bone bone desired (get old-world (:parent bone))) :length (:length new-bone))
              updated (data/update-bone document (:id bone) (select-keys replacement [:x :y :rotation :scale-x :scale-y :shear-x :shear-y :length]))]
          (compensate-edit (assoc context :state (atom (assoc @(:state context) :compensate-bones true :compensate-images true))) document updated))
        (reduce (fn reparent-created-slot [result slot-id]
                  (let [slot (entity (:slots document) slot-id)
                        attachment (:attachment slot)
                        transforms (data/world-transforms (:bones result))
                        old (get transforms (:bone slot)) new (get transforms create-id)
                        matrix (geometry/compose-transforms (or (geometry/inverse-transform new)
                                                                (throw (ex-info (tr context "singular-bone") {}))) old)
                        linear (assoc matrix 4 0.0 5 0.0)
                        updated (cond
                                  (nil? attachment) nil
                                  (:weights attachment) attachment
                                  (= "region" (:type attachment "region")) (geometry/compensate-region attachment old new)
                                  (:vertices attachment) (update attachment :vertices
                                                                 #(coll/into-> (partitionv 2 %) [] (mapcat (fn [xy] (geometry/transform-point matrix xy)))))
                                  :else (throw (ex-info (tr context "create-attachment-unsupported") {})))
                        result (data/update-slot result slot-id (cond-> {:bone create-id} updated (assoc :attachment updated)))]
                    (if (or (nil? (:vertices attachment)) (:weights attachment))
                      result
                      (update result :animations
                              (fn [animations]
                                (mapv (fn [animation]
                                        (update animation :deforms
                                                (fn [tracks]
                                                  (mapv (fn [track]
                                                          (if (not= slot-id (:slot track)) track
                                                              (update track :keys
                                                                      (fn [keys]
                                                                        (mapv #(update % :vertices
                                                                                       (fn [offsets] (coll/into-> (partitionv 2 offsets) []
                                                                                                       (mapcat (fn [xy] (geometry/transform-point linear xy)))))) keys))))) tracks)))) animations))))))
                generated slots)))))

(defn- creation-events! [context]
  (let [^Canvas canvas (:canvas context)
        state (:state context)]
    (when-let [handlers (ui/user-data canvas ::creation-handlers)]
      (doseq [[event-type handler] handlers] (.removeEventFilter canvas event-type ^javafx.event.EventHandler handler)))
    (let [pressed (ui/event-handler event
                    (when (and (= "create" (:tool @state)) (= MouseButton/PRIMARY (.getButton ^MouseEvent event)))
                      (.consume ^MouseEvent event) (.requestFocus canvas)
                      (if (not= "setup" (:mode @state))
                        (message! context (tr context "create-setup-only"))
                        (let [doc (document context) current @state
                              x (.getX ^MouseEvent event) y (.getY ^MouseEvent event)
                              parent (or (selected-bone context doc) (first (:bones doc)))
                              hit (creation-bone-at context doc x y)
                              shortcut (.isShortcutDown ^MouseEvent event)
                              recreate (.isAltDown ^MouseEvent event)
                              plan (when (and shortcut (:show-images current true))
                                     (render/render-plan (render-slots context doc (sampled-slots context doc) (evaluated-pose context doc))))
                              attachment (selection/pick-slot plan [x y])]
                          (cond
                            shortcut
                            (let [original (vec (:creation-slots current []))
                                  selected (if attachment
                                             (if (coll/any? #{attachment} original) (filterv #(not= attachment %) original) (conj original attachment)) original)]
                              (swap! state assoc :selected-attachment nil :tree-selection nil :selected-kind :bone :selected (:id parent) :selected-bones #{(:id parent)}
                                     :selected-slots (set selected) :creation-slots selected
                                     :drag {:creation true :pick true :start [x y] :original original :document doc :bone parent}))
                            (and (not recreate) hit (not= hit (:id parent)))
                            (do (set-selection! context :bone hit) (swap! state dissoc :creation-slots))
                            (and recreate (nil? (selected-bone context doc)))
                            (message! context (tr context "select-bone-first"))
                            :else
                            (let [slots (if recreate [] (vec (:creation-slots current [])))
                                  base (or (first slots) "bone")
                                  id (if (and (pos? (count slots)) (nil? (entity (:bones doc) base))) base (unique-id (:bones doc) base))]
                              (swap! state dissoc :draft :selection-box :bone-selection-box :slot-selection-box)
                              (swap! state assoc :playing false :auto-fit false
                                     :drag {:creation true :document doc :start [x y] :world (world context x y) :bone parent
                                            :create-id id :recreate recreate :slots slots :keep-parent (.isShiftDown ^MouseEvent event)})))))))
          dragged (ui/event-handler event
                    (when-let [drag (when (get-in @state [:drag :creation]) (:drag @state))]
                      (.consume ^MouseEvent event)
                      (let [x (.getX ^MouseEvent event) y (.getY ^MouseEvent event)]
                        (if (:pick drag)
                          (let [plan (render/render-plan (render-slots context (:document drag) (sampled-slots context (:document drag)) (evaluated-pose context (:document drag))))
                                hits (selection/box-slots plan (:start drag) [x y])
                                selected (coll/into-> (sort hits) (:original drag) (remove (set (:original drag))))]
                            (swap! state assoc :creation-slots selected :selected-slots (set selected)
                                   :slot-selection-box {:start (:start drag) :current [x y]}))
                          (when-let [draft (attempt! context #(creation-document context drag (world context x y)))]
                            (swap! state assoc :draft draft))))))
          released (ui/event-handler event
                     (when-let [drag (when (get-in @state [:drag :creation]) (:drag @state))]
                       (.consume ^MouseEvent event)
                       (when-not (:pick drag)
                         (let [x (.getX ^MouseEvent event) y (.getY ^MouseEvent event)
                               [sx sy] (:start drag)
                               target (if (< (Math/hypot (- x sx) (- y sy)) 3.0) (:world drag) (world context x y))]
                           (attempt! context
                                     (fn commit-created-bone []
                                       ;; Validate release; ignore stale draft.
                                       ;; Commit only a valid final position.
                                       (commit! context (creation-document context drag target))
                                       (set-selection! context :bone
                                                       (if (or (:recreate drag) (:keep-parent drag) (.isShiftDown ^MouseEvent event))
                                                         (:id (:bone drag)) (:create-id drag)))
                                       (swap! state dissoc :creation-slots)))))
                       (swap! state dissoc :draft :drag :slot-selection-box)))
          cancelled (ui/event-handler event
                      (when (and (get-in @state [:drag :creation])
                                 (= KeyCode/ESCAPE (.getCode ^javafx.scene.input.KeyEvent event)))
                        (swap! state dissoc :draft :drag :slot-selection-box)
                        (.consume ^javafx.scene.input.KeyEvent event)))
          handlers [[javafx.scene.input.KeyEvent/KEY_PRESSED cancelled] [MouseEvent/MOUSE_PRESSED pressed] [MouseEvent/MOUSE_DRAGGED dragged] [MouseEvent/MOUSE_RELEASED released]]]
      (doseq [[event-type handler] handlers] (.addEventFilter canvas event-type handler))
      (ui/user-data! canvas ::creation-handlers handlers))))

(defn- gizmo-axis [context doc x y]
  (when-let [bone (selected-bone context doc)]
    (when (#{"move" "scale" "shear"} (:tool @(:state context)))
      (let [transforms (:transforms (evaluated-pose context doc))
            [px py] (screen context (or (:pivot (mesh-manipulator context doc)) (point (get transforms (:id bone)) [0.0 0.0])))
            axes (tools/axes bone transforms (:coordinate-space @(:state context) "parent") (:tool @(:state context)))]
        (coll/first-where some?
                          (mapv (fn [index [dx dy]]
                                  (let [along (+ (* (- x px) dx) (* (- py y) dy))
                                        across (- (* (- x px) dy) (* (- py y) dx))]
                                    (when (and (< 12.0 along (+ transform-handle-length 10.0)) (< (abs across) 12.0)) index)))
                                [0 1] axes))))))

(declare key-properties! switch-workspace!)

(defn- key-edited! [context]
  (when-let [pending (tools/pending-document @(:state context) (baseline-document context))]
    (attempt! context #(commit! context pending))))

(defn- rigging-events! [context]
  (let [state (:state context) ^Canvas canvas (:canvas context)
        ^Node tree (:tree context) ^Node root (:root context)]
    (doseq [[^Node node type handler] (ui/user-data canvas ::rigging-handlers)]
      (.removeEventFilter node type ^javafx.event.EventHandler handler))
    (let [pressed (ui/event-handler event
                    (when (= MouseButton/PRIMARY (.getButton ^MouseEvent event))
                      (let [doc (document context) current @state
                            x (.getX ^MouseEvent event) y (.getY ^MouseEvent event)
                            bone (creation-bone-at context doc x y)
                            binding (:binding current)]
                        (cond
                          binding
                          (do (.consume ^MouseEvent event) (.requestFocus canvas)
                              (if bone
                                (pick-binding! context :bone bone)
                                (when-not (:slot binding)
                                  (let [plan (render/render-plan (render-slots context doc (sampled-slots context doc) (evaluated-pose context doc)))]
                                    (when-let [slot (selection/pick-slot plan [x y])]
                                      (pick-binding! context :slot slot))))))
                          (and (= "weights" (:tool current)) bone
                               (= "mesh" (get-in (selected-slot context doc) [:attachment :type])))
                          (do (.consume ^MouseEvent event)
                              (select-weight-bones! context [bone]))))))
          tree-pressed (ui/event-handler event
                         (when (and (:binding @state) (= MouseButton/PRIMARY (.getButton ^MouseEvent event)))
                           (loop [node (.getTarget ^MouseEvent event)]
                             (when (instance? Node node)
                               (if (instance? javafx.scene.control.TreeCell node)
                                 (let [{:keys [kind id]} (.getItem ^javafx.scene.control.TreeCell node)]
                                   (.consume ^MouseEvent event)
                                   (when (#{:bone :slot} kind) (pick-binding! context kind id)))
                                 (recur (.getParent ^Node node)))))))
          escaped (ui/event-handler event
                    (when (and (:binding @state)
                               (= KeyCode/ESCAPE (.getCode ^javafx.scene.input.KeyEvent event)))
                      (.consume ^javafx.scene.input.KeyEvent event)
                      (if (and (get-in @state [:binding :slot]) (pos? (count (get-in @state [:binding :bones]))))
                        (finish-binding! context)
                        (swap! state dissoc :binding))))
          deleted (ui/event-handler event
                    (when (#{KeyCode/DELETE KeyCode/BACK_SPACE} (.getCode ^javafx.scene.input.KeyEvent event))
                      (let [target (.getTarget ^javafx.scene.input.KeyEvent event)
                            in-tree (loop [node target]
                                      (cond (instance? javafx.scene.control.TextInputControl node) false
                                            (= node tree) (some? tree)
                                            (instance? Node node) (recur (.getParent ^Node node))
                                            :else false))]
                        (when (or in-tree (and (= target canvas) (= :bone (:selected-kind @state))))
                          (.consume ^javafx.scene.input.KeyEvent event)
                          (delete-selection! context)))))
          handlers (cond-> [[canvas MouseEvent/MOUSE_PRESSED pressed]
                            [canvas javafx.scene.input.KeyEvent/KEY_PRESSED deleted]]
                     tree (conj [tree MouseEvent/MOUSE_PRESSED tree-pressed]
                                [tree javafx.scene.input.KeyEvent/KEY_PRESSED deleted])
                     root (conj [root javafx.scene.input.KeyEvent/KEY_PRESSED escaped]))]
      (doseq [[^Node node type handler] handlers] (.addEventFilter node type handler))
      (ui/user-data! canvas ::rigging-handlers handlers))))

(defn- accumulate-rotation! [context x y]
  (when-let [{:keys [rotation-basis rotation-origin rotation-last] :as drag} (:drag @(:state context))]
    (when rotation-basis
      (let [[px py] (point rotation-basis (world context x y))
            [ox oy] rotation-origin
            dx (- px ox) dy (- py oy)]
        ;; The pivot has no angle; ignore it instead of introducing a jump.
        (when (> (Math/hypot dx dy) 1.0e-8)
          (let [angle (Math/atan2 dy dx)
                delta (if rotation-last (Math/atan2 (Math/sin (- angle rotation-last)) (Math/cos (- angle rotation-last))) 0.0)]
            (swap! (:state context) update :drag assoc
                   :rotation-last angle :rotation-delta (+ (:rotation-delta drag 0.0) (Math/toDegrees delta)))))))))

(defn- flush-drag-input! [context]
  (when-let [pending (ui/user-data (:canvas context) ::drag-input)]
    (when-let [{:keys [event handler]} @pending]
      (reset! pending nil)
      (when (:drag @(:state context))
        (.handle ^javafx.event.EventHandler handler event)))))

(defn- coalesce-drag-events! [context]
  (let [^Canvas canvas (:canvas context)
        pending (atom nil)
        moved (volatile! false)
        press (.getOnMousePressed canvas)
        drag (.getOnMouseDragged canvas)
        release (.getOnMouseReleased canvas)]
    (ui/user-data! canvas ::drag-input pending)
    (.setOnMousePressed canvas
                        (ui/event-handler event
                          (reset! pending nil)
                          (vreset! moved false)
                          (.handle press event)))
    (.setOnMouseDragged canvas
                        (ui/event-handler event
                          (let [gesture (:drag @(:state context))]
                            (accumulate-rotation! context (.getX ^MouseEvent event) (.getY ^MouseEvent event))
                            ;; Remember out-and-back movement before coalescing.
                            (when (and (:secondary gesture) (not (:pan-moved gesture))
                                       (> (Math/hypot (- (.getX ^MouseEvent event) (first (:start gesture)))
                                                      (- (.getY ^MouseEvent event) (second (:start gesture)))) 3.0))
                              (swap! (:state context) assoc-in [:drag :pan-moved] true))
                            (when (and (:clear-on-click gesture)
                                       (> (Math/hypot (- (.getX ^MouseEvent event) (first (:start gesture)))
                                                      (- (.getY ^MouseEvent event) (second (:start gesture)))) 3.0))
                              (swap! (:state context) assoc-in [:drag :clear-on-click] false))
                            ;; Retain all brush and creation samples.
                            (if (and gesture (not (:brush gesture)) (not (:create-id gesture))
                                     (#{"move" "rotate" "scale" "shear" "mesh" "path" "pose"} (:tool gesture)))
                              (do (vreset! moved true)
                                  (reset! pending {:event event :handler drag})
                                  (.consume ^MouseEvent event))
                              (.handle drag event)))))
    (.setOnMouseReleased canvas
                         (ui/event-handler event
                           (accumulate-rotation! context (.getX ^MouseEvent event) (.getY ^MouseEvent event))
                           (when-let [gesture (:drag @(:state context))]
                             (when (and @moved
                                        (or @pending (not= (:last-point gesture) [(.getX ^MouseEvent event) (.getY ^MouseEvent event)])))
                               (reset! pending {:event (.copyFor ^MouseEvent event (.getSource ^MouseEvent event) (.getTarget ^MouseEvent event) MouseEvent/MOUSE_DRAGGED)
                                                :handler drag})))
                           (flush-drag-input! context)
                           (.handle release event)))))

(defn- canvas-events! [context]
  (let [^Canvas canvas (:canvas context)]
    (.setFocusTraversable canvas true)
    (.setOnMouseMoved canvas
                      (ui/event-handler event
                        (let [x (.getX ^MouseEvent event) y (.getY ^MouseEvent event)
                              doc (document context) state @(:state context)
                              plan (when (and (not (:drag state)) (:show-images state true))
                                     (render/render-plan (render-slots context doc (sampled-slots context doc) (evaluated-pose context doc))))]
                          (swap! (:state context) assoc :pointer [x y] :hover-slot (selection/pick-slot plan [x y])
                                 :hover-vertex (when (and (#{"move" "rotate" "scale" "shear" "mesh"} (:tool state)) (= "mesh" (get-in (selected-slot context doc) [:attachment :type])))
                                                 (nearest-vertex context doc x y))))))
    (.setOnMouseExited canvas
                       (ui/event-handler _ (swap! (:state context) dissoc :pointer :hover-slot :hover-vertex)))
    (.setOnMousePressed canvas
                        (ui/event-handler event
                          (.requestFocus canvas)
                          (let [doc (document context) state @(:state context)
                                x (.getX ^MouseEvent event) y (.getY ^MouseEvent event)
                                middle (= MouseButton/MIDDLE (.getButton ^MouseEvent event))
                                secondary (= MouseButton/SECONDARY (.getButton ^MouseEvent event))
                                pan (or secondary middle)
                                box-select false
                                primary (= MouseButton/PRIMARY (.getButton ^MouseEvent event))
                                peer (when primary (workspace-view/hit-label (workspace-preview context doc) x y))
                                lattice-hit (when (and primary (not peer)) (hit-lattice-handle context doc x y))
                                controller (when (and primary (not lattice-hit) (#{"move" "pose" "rotate" "scale" "shear"} (:tool state)))
                                             (control-at context doc (:transforms (evaluated-pose context doc)) x y))
                                controller-switch (and controller (not= controller (:selected state)))
                                axis (when (and primary (not controller-switch)) (gizmo-axis context doc x y))
                                rotation-handle (and primary (not controller-switch) (rotation-handle-hit? (bone-rotation-handle context doc) x y))
                                create-bone (and primary (= "create" (:tool state)) (= "setup" (:mode state)))
                                slot (selected-slot context doc)
                                mesh-frame (when-not controller (mesh-manipulator context doc))
                                mesh-tool (and (editable-preview-attachment context doc)
                                               (or (and (= "mesh" (get-in slot [:attachment :type])) (#{"mesh" "weights"} (:tool state)))
                                                   (and (#{"path" "boundingbox" "clipping"} (get-in slot [:attachment :type])) (= "path" (:tool state)))))
                                vertex (when (and primary (not controller) (or mesh-tool (#{"move" "rotate" "scale" "shear"} (:tool state))))
                                         (nearest-vertex context doc x y))
                                edge (when (and primary mesh-tool (= "mesh" (:tool state)) (= "setup" (:mode state))
                                                (nil? vertex) (not= "create" (:mesh-mode state)))
                                       (nearest-mesh-edge context doc x y))
                                other-slot (when (and primary (nil? edge) (or mesh-frame mesh-tool) (nil? vertex) (nil? axis) (:show-images state true))
                                             (let [hit (selection/pick-slot (render/render-plan (render-slots context doc (sampled-slots context doc) (evaluated-pose context doc))) [x y])]
                                               (when (and hit (not= hit (:id slot))) hit)))
                                additive (or (.isShortcutDown ^MouseEvent event) (.isShiftDown ^MouseEvent event))
                                pivot-drag (and primary mesh-frame (#{"rotate" "scale"} (:tool state))
                                                (or (nil? vertex) (.isAltDown ^MouseEvent event))
                                                (let [[px py] (screen context (:pivot mesh-frame))]
                                                  (< (Math/hypot (- x px) (- y py)) 8.0)))
                                vertex-box (and (nil? edge) (or mesh-frame mesh-tool) (or box-select (and primary additive (nil? vertex))))
                                mesh-transform (and primary mesh-frame (nil? edge) (nil? vertex) (not additive) (not pivot-drag) (nil? other-slot))
                                selection (:vertices state #{})
                                brush (and primary (not additive) mesh-tool (= "weights" (:tool state)) (not= "direct" (:brush-mode state)))
                                create (and primary mesh-tool (= "setup" (:mode state)) (= "mesh" (:tool state)) (= "create" (:mesh-mode state)) (nil? vertex))
                                delete (and primary mesh-tool (= "mesh" (:tool state)) (= "setup" (:mode state)) (or (some? vertex) (some? edge))
                                            (not additive)
                                            (or (= "delete" (:mesh-mode state)) (and (some? vertex) (= 2 (.getClickCount ^MouseEvent event)))))]
                            (cond
                              peer (when (not= peer (:name doc))
                                     (switch-workspace! context #(project/select % peer)))

                              (and primary (= "animate" (:mode state)) (or (:mixer-enabled state) (:mix-enabled state) (:mix-transition state)))
                              (message! context (tr context "mix-readonly"))

                              (or middle primary secondary)
                              (do
                                (when primary (swap! (:state context) assoc :playing false))
                                (cond
                                  pan nil
                                  lattice-hit nil
                                  rotation-handle nil
                                  pivot-drag nil
                                  vertex-box (swap! (:state context) assoc :selection-box {:start [x y] :current [x y] :original (if additive (:vertices state #{}) #{})}
                                                    :vertices (if additive (:vertices state #{}) #{}))
                                  mesh-transform nil
                                  box-select (swap! (:state context) assoc :bone-selection-box
                                                    {:start [x y] :current [x y] :original (if additive (:selected-bones state #{}) #{})})
                                  create-bone nil
                                  delete (do (swap! (:state context) assoc :mesh-edge edge :vertices (if edge (set edge) (if (contains? selection vertex) selection #{vertex})))
                                             (delete-vertices! context))
                                  edge (swap! (:state context) assoc :mesh-edge edge :vertices (if additive (into selection edge) (set edge)) :inspector-token nil)
                                  create (attempt! context #(edit-mesh! context
                                                                        (fn [attachment binding]
                                                                          (mesh/insert-vertex attachment
                                                                                              (geometry/inverse-transform-point (:slot-transform binding) (world context x y))))))
                                  brush (when-let [draft (attempt! context #(brush-document context doc (world context x y) (:brush-strength state)))]
                                          (swap! (:state context) assoc :draft draft))
                                  (some? vertex) (swap! (:state context) assoc :mesh-edge nil :vertex vertex
                                                        :vertices (cond additive ((if (contains? selection vertex) disj conj) selection vertex)
                                                                        (contains? selection vertex) selection
                                                                        :else #{vertex})
                                                        :inspector-token nil)
                                  other-slot (do (set-selection! context :slot other-slot)
                                                 (swap! (:state context) assoc :tool "move" :vertices #{} :inspector-token nil))
                                  mesh-tool (swap! (:state context) assoc :mesh-edge nil :selection-box {:start [x y] :current [x y] :original (if additive selection #{})}
                                                   :vertices (if additive selection #{}))
                                  (and (nil? axis) (not mesh-tool))
                                  (let [transforms (:transforms (evaluated-pose context doc))
                                        hit (bone-at context doc (pose context doc) transforms x y)]
                                    (cond
                                      (and (not (false? (:show-bones state))) hit)
                                      (let [id hit previous (:selected-bones state #{})]
                                        (swap! (:state context) assoc :selected id :selected-attachment nil :tree-selection nil :selected-kind :bone)
                                        (when (or additive (not (contains? previous id)))
                                          (set-selection! context :bone id)
                                          (when additive
                                            (let [ids ((if (contains? previous id) disj conj) previous id)]
                                              (swap! (:state context) assoc :selected-bones ids
                                                     :selected (if (contains? ids id) id (first (sort ids))))))))
                                      :else
                                      (let [plan (when (:show-images state true)
                                                   (render/render-plan (render-slots context doc (sampled-slots context doc) (evaluated-pose context doc))))]
                                        (if-let [hit (selection/pick-slot plan [x y])]
                                          (let [previous (:selected-slots state #{})
                                                selected (cond additive ((if (contains? previous hit) disj conj) previous hit)
                                                               (contains? previous hit) previous
                                                               :else #{hit})
                                                hit-slot (entity (:slots (sampled-slots context doc)) hit)
                                                att-type (get-in hit-slot [:attachment :type])]
                                            (set-selection! context :slot (if (contains? selected hit) hit (first (sort selected))))
                                            (swap! (:state context) assoc :selected-slots selected)
                                            (when (and (= 2 (.getClickCount ^MouseEvent event)) (not additive))
                                              (cond
                                                (= "mesh" att-type) (select-tool! context "mesh")
                                                (contains? #{"path" "boundingbox" "clipping"} att-type) (select-tool! context "path"))))
                                          (cond
                                            (and (not additive) (= :bone (:selected-kind state))
                                                 (selected-bone context doc)
                                                 (#{"move" "rotate" "scale" "shear"} (:tool state))) nil

                                            (or (= :bone (:selected-kind state)) (false? (:show-images state)))
                                            (swap! (:state context) assoc :bone-selection-box
                                                   {:start [x y] :current [x y] :original (if additive (:selected-bones state #{}) #{})}
                                                   :selected-bones (if additive (:selected-bones state #{}) #{}))

                                            :else
                                            (swap! (:state context) assoc :slot-selection-box
                                                   {:start [x y] :current [x y] :original (if additive (:selected-slots state #{}) #{})}
                                                   :selected-slots (if additive (:selected-slots state #{}) #{})
                                                   :selected-attachment nil :tree-selection nil :selected-kind :slot :selected nil :selected-bones #{})))))))
                                (when-not (or create delete other-slot)
                                  (swap! (:state context) assoc :drag {:document doc :start [x y] :world (world context x y)
                                                                       :clear-on-click (and primary (not additive) (not create-bone) (not brush)
                                                                                            (nil? vertex) (nil? edge) (nil? axis) (not rotation-handle) (not pivot-drag)
                                                                                            (not controller) (not peer)
                                                                                            (or (false? (:show-bones state))
                                                                                                (nil? (bone-at context doc (pose context doc) (:transforms (evaluated-pose context doc)) x y)))
                                                                                            (or (false? (:show-images state))
                                                                                                (nil? (selection/pick-slot
                                                                                                        (render/render-plan (render-slots context doc (sampled-slots context doc) (evaluated-pose context doc))) [x y]))))
                                                                       :last-point [x y] :brush brush :axis axis :rotation-handle rotation-handle
                                                                       :lattice-hit lattice-hit
                                                                       :pivot-drag pivot-drag :mesh-frame (when (and (not lattice-hit) (or mesh-transform pivot-drag)) mesh-frame)
                                                                       :create-id (when create-bone (unique-id (:bones doc) "bone"))
                                                                       :keep-parent (.isShiftDown ^MouseEvent event)
                                                                       :ik-target (when (and (contains? #{"move" "pose"} (:tool state))
                                                                                             (= :bone (:selected-kind @(:state context))))
                                                                                    (ik-child-target context doc (selected-bone context doc)))
                                                                       :pose-origin (when (= "pose" (:tool state))
                                                                                      (when-let [bone (selected-bone context doc)]
                                                                                        (let [[bx by] (screen context (point (get (:transforms (evaluated-pose context doc)) (:id bone)) [0.0 0.0]))]
                                                                                          (< (Math/hypot (- x bx) (- y by)) 12.0))))
                                                                       :pan pan :secondary secondary :pan-origin [(:pan-x state) (:pan-y state)]
                                                                       :vertices (:vertices @(:state context))
                                                                       :vertex (or vertex (first edge)) :mesh-mode (:mesh-mode state) :bone (selected-bone context doc) :tool (:tool state)}))))
                            (when-let [drag (:drag @(:state context))]
                              (when (and primary (= "rotate" (:tool drag)) (:bone drag)
                                         (not (:mesh-frame drag)) (nil? (:vertex drag))
                                         (not (:slot-selection-box @(:state context))) (not (:bone-selection-box @(:state context))))
                                (let [bone (:bone drag)
                                      transforms (:transforms (evaluated-pose context doc))
                                      basis (if (= "world" (:coordinate-space state)) geometry/identity-transform
                                                (geometry/inverse-transform (get transforms (:parent bone) geometry/identity-transform)))
                                      origin (when basis (point basis (point (get transforms (:id bone)) [0.0 0.0])))]
                                  (when basis
                                    (swap! (:state context) update :drag assoc :rotation-basis basis :rotation-origin origin)
                                    (accumulate-rotation! context x y)))))
                            (.consume ^MouseEvent event))))
    (.setOnMouseDragged canvas
                        (ui/event-handler event
                          (when-let [{:keys [document start pan pan-origin vertex vertices bone tool brush last-point] :as drag} (:drag @(:state context))]
                            (let [x (.getX ^MouseEvent event) y (.getY ^MouseEvent event)
                                  target (world context x y) state @(:state context)]
                              (swap! (:state context) assoc :pointer [x y] :snap-rotation (.isShiftDown ^MouseEvent event))
                              (cond
                                (:lattice-hit drag)
                                (let [{:keys [col row entry]} (:lattice-hit drag)
                                      base-lattice (:lattice entry)
                                      updated-lattice (tools-extra/move-lattice-point base-lattice col row target)
                                      deformed (tools-extra/evaluate-lattice updated-lattice)]
                                  (swap! (:state context) assoc :lattice (assoc entry :lattice updated-lattice))
                                  (attempt! context
                                            (fn []
                                              (let [changed (apply-lattice-deformation context document (:rest-vertices base-lattice) deformed)]
                                                (when changed (swap! (:state context) assoc :draft changed))))))
                                (:pivot-drag drag)
                                (let [frame (:mesh-frame drag)
                                      nearest (first (sort-by second (mapv (fn [position]
                                                                             (let [[px py] (screen context position)]
                                                                               [position (Math/hypot (- x px) (- y py))])) (:points frame))))
                                      position (if (and nearest (< (second nearest) 10.0)) (first nearest) target)]
                                  (swap! (:state context) assoc :mesh-pivot {:token (:token frame) :point position}))
                                pan (when (or (:pan-moved drag) (> (Math/hypot (- x (first start)) (- y (second start))) 3.0))
                                      (swap! (:state context) assoc
                                             :auto-fit false :pan-x (+ (first pan-origin) (- x (first start)))
                                             :pan-y (+ (second pan-origin) (- y (second start)))))
                                (:slot-selection-box state)
                                (let [{start :start original :original} (:slot-selection-box state)
                                      plan (if (:show-images state true)
                                             (render/render-plan (render-slots context document (sampled-slots context document) (evaluated-pose context document))) [])
                                      hits (into original (selection/box-slots plan start [x y]))]
                                  (swap! (:state context) assoc :selected-slots hits :selected-attachment nil :tree-selection nil :selected-kind :slot :selected (first (sort hits))
                                         :slot-selection-box {:start start :current [x y] :original original}))
                                (:bone-selection-box state)
                                (let [{[sx sy] :start original :original} (:bone-selection-box state)
                                      transforms (:transforms (evaluated-pose context document))
                                      hits (into original (keep (fn [bone]
                                                                  (let [[px py] (screen context (point (get transforms (:id bone)) [0.0 0.0]))]
                                                                    (when (and (<= (min sx x) px (max sx x)) (<= (min sy y) py (max sy y))) (:id bone))))) (:bones document))]
                                  (swap! (:state context) assoc :selected-bones hits :selected-attachment nil :tree-selection nil :selected-kind :bone :selected (first (sort hits))
                                         :bone-selection-box {:start [sx sy] :current [x y] :original original}))
                                (:selection-box state)
                                (let [{:keys [start original]} (:selection-box state)
                                      [sx sy] start
                                      slot (selected-slot context document)
                                      points (partitionv 2 (attachment-points context document slot (:transforms (evaluated-pose context document))))
                                      hits (into original
                                                 (keep-indexed (fn [index xy]
                                                                 (let [[px py] (screen context xy)]
                                                                   (when (and (<= (min sx x) px (max sx x)) (<= (min sy y) py (max sy y))) index)))) points)]
                                  (swap! (:state context) assoc :vertices hits :vertex (or (first (sort hits)) 0)
                                         :selection-box (assoc (:selection-box state) :current [x y])))
                                :else
                                (attempt! context
                                          (fn []
                                            (let [changed (cond
                                                            (:mesh-frame drag)
                                                            (transform-vertices context document (get-in drag [:mesh-frame :selection])
                                                                                (mesh-transform-matrix (:mesh-frame drag) tool (:world drag) target (:axis drag) (.isShiftDown ^MouseEvent event)))
                                                            (:create-id drag)
                                                            (create-bone-drag context document bone (:world drag) target (:create-id drag))
                                                            (:ik-target drag)
                                                            (drag-ik-child context document bone (:ik-target drag) (:world drag) target)
                                                            (and bone (= "pose" tool))
                                                            (if (:pose-origin drag)
                                                              (drag-bone context document bone "move" (:world drag) target)
                                                              (if-let [solved (drag-pose-chain context document bone target)]
                                                                solved
                                                                (let [transforms (:transforms (evaluated-pose context document))
                                                                      origin (point (get transforms (:id bone)) [0.0 0.0])
                                                                      angle (Math/toDegrees (Math/atan2 (- (second target) (second origin)) (- (first target) (first origin))))]
                                                                  (change-displayed-value (assoc context :state (atom (assoc state :coordinate-space "world"))) document bone "rotation" angle))))
                                                            (and (#{"move" "rotate" "scale" "shear" "mesh" "path"} tool)
                                                                 (or (not= "mesh" tool) (not= "create" (:mesh-mode drag)))
                                                                 (some? vertex) (contains? vertices vertex))
                                                            (drag-vertices context document vertices (:world drag) target)
                                                            brush
                                                            (brush-document context (or (:draft state) document) target
                                                                            (* (:brush-strength state) (min 1.0 (/ (Math/hypot (- x (first last-point)) (- y (second last-point)))
                                                                                                                   (max 1.0 (* 0.25 (:brush-radius state)))))))
                                                            (and (= "weights" tool) (some? vertex))
                                                            (let [slot (selected-slot context document)
                                                                  bone-id (or (:weight-bone state) (:bone slot))
                                                                  delta (/ (- (second start) y) 200.0)]
                                                              (if (contains? (:locked-bones state) bone-id)
                                                                document
                                                                (reduce (fn [doc index]
                                                                          (let [weight (get (coll/first-where #(= bone-id (:bone %))
                                                                                                              (get-in slot [:attachment :weights index])) :weight
                                                                                            (if (= bone-id (:bone slot)) 1.0 0.0))]
                                                                            (apply-weight! context doc index bone-id (max 0.0 (min 1.0 (+ weight delta))))))
                                                                        document vertices)))
                                                            (and bone (#{"move" "rotate" "scale" "shear"} tool))
                                                            (transform-group context document bone (drag-bone context document bone tool (:world drag) target)))]
                                              (when changed (swap! (:state context) assoc :draft (compensate-edit context document changed)))))))
                              (swap! (:state context) assoc-in [:drag :last-point] [x y])
                              (.consume ^MouseEvent event)))))
    (.setOnMouseReleased canvas
                         (ui/event-handler event
                           (let [state @(:state context) drag (:drag state)]
                             (when (and (:secondary drag) (not (:pan-moved drag))
                                        (<= (Math/hypot (- (.getX ^MouseEvent event) (first (:start drag)))
                                                        (- (.getY ^MouseEvent event) (second (:start drag)))) 3.0))
                               (if (and (= "mesh" (:tool state)) (= "setup" (:mode state)))
                                 (swap! (:state context) assoc :mesh-mode
                                        (case (:mesh-mode state "modify") "modify" "create" "create" "delete" "modify")
                                        :inspector-token nil)
                                 (select-tool! context
                                               (if (and (= "animate" (:mode state)) (= "create" (:previous-tool state)))
                                                 "move" (:previous-tool state "rotate")))))
                             (when-let [id (:create-id drag)]
                               (attempt! context #(commit! context (or (:draft state)
                                                                       (create-bone-drag context (:document drag) (:bone drag) (:world drag) (:world drag) id))))
                               (set-selection! context :bone (if (:keep-parent drag) (:id (:bone drag)) id)))
                             (when (and (= "setup" (:mode state)) (= "mesh" (:tool drag)) (= "create" (:mesh-mode drag)) (some? (:vertex drag)))
                               (let [x (.getX ^MouseEvent event) y (.getY ^MouseEvent event)
                                     shift (.isShiftDown ^MouseEvent event)
                                     target (when-not shift (nearest-vertex context (document context) x y))
                                     start (:vertex drag)]
                                 (when (> (Math/hypot (- x (first (:start drag))) (- y (second (:start drag)))) 3.0)
                                   (attempt! context
                                             #(edit-mesh! context
                                                          (fn create-mesh-edge [attachment binding]
                                                            (if (some? target)
                                                              (mesh/connect-vertices attachment [start target])
                                                              (let [[sx sy] (:world drag)
                                                                    [tx ty] (world context x y)
                                                                    point (if-not shift [tx ty]
                                                                                  (if (> (abs (- tx sx)) (abs (- ty sy))) [tx sy] [sx ty]))
                                                                    inserted (mesh/insert-vertex attachment (geometry/inverse-transform-point (:slot-transform binding) point))
                                                                    end (first (:selection inserted))
                                                                    connected (mesh/connect-vertices (:mesh inserted) [start end])]
                                                                (assoc inserted :mesh (:mesh connected) :selection (:selection connected))))))))))
                             (when-not (:create-id drag)
                               (when-let [draft (:draft state)] (attempt! context #(commit-pose! context draft))))
                             (when (:lattice-hit drag)
                               (when-let [entry (:lattice @(:state context))]
                                 (let [committed (document context)
                                       slot (selected-slot context committed)
                                       world-verts (when slot (vec (attachment-points context committed slot (:transforms (evaluated-pose context committed)))))]
                                   (when (>= (count world-verts) 6)
                                     (swap! (:state context) assoc-in [:lattice :lattice :rest-vertices] world-verts)))))
                             (when (and (:clear-on-click drag) (nil? (:draft state))
                                        (<= (Math/hypot (- (.getX ^MouseEvent event) (first (:start drag)))
                                                        (- (.getY ^MouseEvent event) (second (:start drag)))) 3.0))
                               (set-selection! context nil nil)
                               (swap! (:state context) assoc :weight-slot nil :weight-bone nil :weight-bones #{} :tree-selection-token nil)))
                           (swap! (:state context) dissoc :drag :selection-box :bone-selection-box :slot-selection-box)
                           (.consume ^MouseEvent event)))
    (.setOnScroll canvas
                  (ui/event-handler event
                    (let [x (.getX ^ScrollEvent event) y (.getY ^ScrollEvent event)
                          [wx wy] (world context x y)
                          zoom (max 0.05 (min 20.0 (* (:zoom @(:state context)) (Math/pow 1.0015 (.getDeltaY ^ScrollEvent event)))))]
                      (swap! (:state context) assoc :auto-fit false :zoom zoom :pan-x (- x (* wx zoom)) :pan-y (+ y (* wy zoom))))
                    (.consume ^ScrollEvent event)))
    (.setOnKeyPressed canvas
                      (ui/event-handler event
                        (let [state @(:state context)
                              mesh-tool (or (mesh-manipulator context (document context)) (#{"mesh" "weights" "path"} (:tool state)))
                              code (.getCode ^javafx.scene.input.KeyEvent event)]
                          (cond
                            (.isDigitKey code)
                            (let [digit (.getName code)]
                              (if (.isShortcutDown ^javafx.scene.input.KeyEvent event)
                                (swap! (:state context) assoc-in [:selection-groups digit] (select-keys state [:selected-kind :selected :selected-bones :selected-slots :selected-attachment :tree-selection]))
                                (when-let [saved (get-in state [:selection-groups digit])]
                                  (swap! (:state context) #(merge % {:selected-attachment nil :tree-selection nil :selected-bones #{} :selected-slots #{}} saved)))))
                            (#{KeyCode/PAGE_UP KeyCode/PAGE_DOWN} code)
                            (let [history (:selection-history state [])
                                  index (max 0 (min (dec (count history)) (+ (:selection-index state (dec (count history))) (if (= KeyCode/PAGE_UP code) -1 1))))]
                              (when (pos? (count history))
                                (swap! (:state context) #(merge % {:selected-attachment nil :tree-selection nil :selected-bones #{} :selected-slots #{}} (nth history index) {:selection-index index :selection-replay true}))))
                            (and (not mesh-tool) (= KeyCode/A code) (.isShortcutDown ^javafx.scene.input.KeyEvent event))
                            (swap! (:state context) assoc :selected-bones (into #{} (map :id) (:bones (document context))))
                            (and mesh-tool (= KeyCode/A code) (.isShortcutDown ^javafx.scene.input.KeyEvent event))
                            (swap! (:state context) assoc :vertices (set (range (quot (count (get-in (selected-slot context (document context)) [:attachment :vertices])) 2))))
                            (and (= KeyCode/ESCAPE code) (= "setup" (:mode state)) (= "mesh" (:tool state)))
                            (do (swap! (:state context) dissoc :draft :drag :selection-box :mesh-edge)
                                (swap! (:state context) assoc :tool "move" :vertices #{} :inspector-token nil))
                            (= KeyCode/ESCAPE code) (do (swap! (:state context) dissoc :draft :drag :selection-box :bone-selection-box :slot-selection-box :creation-slots) (set-selection! context nil nil))
                            (and (= KeyCode/L code) (.isShortcutDown ^javafx.scene.input.KeyEvent event) (.isShiftDown ^javafx.scene.input.KeyEvent event))
                            (key-properties! context (mapv :property (timeline-tracks context (document context))))
                            (and (= KeyCode/K code) (not (.isShortcutDown ^javafx.scene.input.KeyEvent event))) (key-edited! context)
                            (and (not (.isShortcutDown ^javafx.scene.input.KeyEvent event))
                                 (contains? {KeyCode/C "rotate" KeyCode/V "move" KeyCode/X "scale" KeyCode/Z "shear" KeyCode/G "weights" KeyCode/B "pose" KeyCode/N "create"} code))
                            (select-tool! context (get {KeyCode/C "rotate" KeyCode/V "move" KeyCode/X "scale" KeyCode/Z "shear" KeyCode/G "weights" KeyCode/B "pose" KeyCode/N "create"} code))
                            (#{KeyCode/DELETE KeyCode/BACK_SPACE} code) (cond (= "mesh" (:tool state)) (delete-vertices! context)
                                                                              (#{"weights" "path"} (:tool state)) nil
                                                                              (mesh-manipulator context (document context)) nil
                                                                              :else (delete-selection! context))
                            :else nil)))))
  (creation-events! context)
  (rigging-events! context)
  (ik-events! context)
  (coalesce-drag-events! context))

(defn- timeline-events! [context]
  (let [^Canvas canvas (:timeline context)]
    (.setFocusTraversable canvas true)
    (.setOnMousePressed canvas
                        (ui/event-handler event
                          (.requestFocus canvas)
                          (let [x (.getX ^MouseEvent event) y (.getY ^MouseEvent event)
                                pan (#{MouseButton/MIDDLE MouseButton/SECONDARY} (.getButton ^MouseEvent event))
                                additive (or (.isShortcutDown ^MouseEvent event) (.isShiftDown ^MouseEvent event))
                                doc (baseline-document context)
                                track (get (timeline-tracks context doc) (long (Math/floor (/ (- y 76.0) 23.0))))
                                key (when track (coll/first-where #(< (Math/abs (- x (timeline-x context (:time %)))) 7.0) (:keys track)))
                                ref (when key (key-ref track key))
                                selection (set (selected-key-refs context doc))
                                box (and (not pan) (nil? key) (> y 76.0))
                                time (timeline-time context x)]
                            (when (#{MouseButton/PRIMARY MouseButton/MIDDLE MouseButton/SECONDARY} (.getButton ^MouseEvent event))
                              (swap! (:state context) assoc :timeline-drag {:x x :y y :scroll-origin (.getVvalue ^ScrollPane (:timeline-scroll context)) :pan pan :box box :origin (:timeline-pan @(:state context)) :track track :key key})
                              (when-not pan
                                (swap! (:state context) assoc :playing false :mode "animate" :time (if key (:time key) time)
                                       :preview-time (if key (:time key) time) :mix-transition nil
                                       :selected-key (when key [(navigation/channel-id track) (:time key)])
                                       :selected-keys (cond (and ref additive) ((if (contains? selection ref) disj conj) selection ref)
                                                            (contains? selection ref) selection
                                                            ref #{ref}
                                                            additive selection
                                                            :else #{}))
                                (when-let [name (:event track)]
                                  (swap! (:state context) assoc :selected-kind :event :selected name))
                                (when box
                                  (swap! (:state context) assoc :key-selection-box {:start [x y] :current [x y] :original (if additive selection #{})})))))
                          (.consume ^MouseEvent event)))
    (.setOnMouseDragged canvas
                        (ui/event-handler event
                          (when-let [{:keys [x y pan box origin scroll-origin]} (:timeline-drag @(:state context))]
                            (cond
                              pan (do (swap! (:state context) assoc :timeline-pan (+ origin (- (.getX ^MouseEvent event) x)))
                                      (let [scroll ^ScrollPane (:timeline-scroll context)
                                            span (max 1.0 (- (.getHeight canvas) (.getHeight (.getViewportBounds scroll))))]
                                        (.setVvalue scroll (max 0.0 (min 1.0 (- scroll-origin (/ (- (.getY ^MouseEvent event) y) span)))))))
                              box (let [[x0 y0] (:start (:key-selection-box @(:state context)))
                                        x1 (.getX ^MouseEvent event) y1 (.getY ^MouseEvent event)
                                        refs (coll/into-> (timeline-tracks context (document context)) #{}
                                               (comp (map-indexed vector)
                                                     (mapcat (fn [[index track]]
                                                               (let [y (+ 87.0 (* 23.0 index))]
                                                                 (coll/into-> (:keys track) []
                                                                   (comp (filter #(and (<= (min y0 y1) y (max y0 y1))
                                                                                       (<= (min x0 x1) (timeline-x context (:time %)) (max x0 x1))))
                                                                         (map #(key-ref track %)))))))))]
                                    (swap! (:state context) #(-> % (assoc-in [:key-selection-box :current] [x1 y1])
                                                                 (assoc :selected-keys (into (get-in % [:key-selection-box :original]) refs)))))
                              (> (Math/abs (- (.getX ^MouseEvent event) x)) 3.0)
                              (do (swap! (:state context) assoc :time (timeline-time context (.getX ^MouseEvent event)))
                                  (swap! (:state context) assoc-in [:timeline-drag :moved] true))))))
    (.setOnMouseReleased canvas
                         (ui/event-handler _
                           (when-let [{:keys [pan track key moved]} (:timeline-drag @(:state context))]
                             (when (and key moved (not pan) (not= (:time key) (:time @(:state context))))
                               (attempt! context
                                         (fn []
                                           (let [doc (baseline-document context) id (:id (animation context doc)) time (:time @(:state context))
                                                 refs (selected-key-refs context doc) delta (- time (:time key))]
                                             (commit! context (timeline/move-keys doc id refs delta {}))
                                             (swap! (:state context) assoc :selected-key [(:property track) time]
                                                    :selected-keys (into #{} (map #(update % :time + delta)) refs))))))
                             (swap! (:state context) dissoc :timeline-drag :key-selection-box))))
    (.setOnKeyPressed canvas
                      (ui/event-handler event
                        (let [code (.getCode ^javafx.scene.input.KeyEvent event)
                              shortcut (.isShortcutDown ^javafx.scene.input.KeyEvent event)]
                          (cond
                            (and shortcut (= KeyCode/A code))
                            (swap! (:state context) assoc :selected-keys
                                   (into #{} (mapcat (fn [track] (mapv #(key-ref track %) (:keys track)))) (timeline-tracks context (document context))))
                            (and shortcut (= KeyCode/C code)) (copy-keys! context)
                            (and shortcut (= KeyCode/V code)) (paste-keys! context)
                            (#{KeyCode/DELETE KeyCode/BACK_SPACE} code) (batch-keys! context timeline/delete-keys nil)
                            (= KeyCode/ESCAPE code) (swap! (:state context) assoc :selected-keys #{} :selected-key nil)
                            :else nil)
                          (when (or (and shortcut (#{KeyCode/A KeyCode/C KeyCode/V} code)) (#{KeyCode/DELETE KeyCode/BACK_SPACE KeyCode/ESCAPE} code))
                            (.consume ^javafx.scene.input.KeyEvent event)))))
    (.setOnScroll canvas
                  (ui/event-handler event
                    (when (> (.getX ^ScrollEvent event) 180.0)
                      (if (or (.isShiftDown ^ScrollEvent event) (> (abs (.getDeltaX ^ScrollEvent event)) (abs (.getDeltaY ^ScrollEvent event))))
                        (swap! (:state context) update :timeline-pan + (.getDeltaX ^ScrollEvent event)
                               (if (.isShiftDown ^ScrollEvent event) (.getDeltaY ^ScrollEvent event) 0.0))
                        (swap! (:state context)
                               (fn zoom-timeline [state]
                                 (let [x (.getX ^ScrollEvent event)
                                       time (/ (- x 180.0 (:timeline-pan state)) (* 120.0 (:timeline-zoom state)))
                                       zoom (max 0.05 (min 100.0 (* (:timeline-zoom state) (Math/exp (* 0.002 (.getDeltaY ^ScrollEvent event))))))]
                                   (assoc state :timeline-zoom zoom :timeline-pan (- x 180.0 (* time 120.0 zoom)))))))
                      (.consume ^ScrollEvent event))))))

(defn- ensure-animation [doc]
  (if (seq (:animations doc)) doc (data/add-animation doc {:id "default" :duration 1.0 :tracks []})))

(defn- background-io! [context task complete]
  (when-not (:busy @(:state context))
    (swap! (:state context) assoc :busy true :playing false)
    (.setDisable ^Node (:root context) true)
    (message! context (tr context "converting"))
    (future
      (let [result (try {:result (task)} (catch Exception exception {:error exception}))]
        (ui/run-later
          (swap! (:state context) assoc :busy false)
          (.setDisable ^Node (:root context) false)
          (when (.getScene ^Node (:root context))
            (if-let [error (:error result)]
              (message! context (.getMessage ^Exception error))
              (try
                (message! context "")
                (complete (:result result))
                (catch Exception exception (message! context (.getMessage exception)))))))))))

(defn- open-mesh-preview! [context topology-mode]
  (attempt! context
            (fn open-mesh-preview []
              (require-current-inspector! context (document context))
              (when-not (= "setup" (:mode @(:state context)))
                (throw (ex-info (tr context "mesh-setup-only") {})))
              (let [before (document context)
                    slot (selected-slot context before)
                    slot-id (:id slot)
                    file (io/file (:project-root context) (string/replace (get-in slot [:attachment :path]) #"^/" ""))]
                (when (and topology-mode (not= "mesh" (get-in slot [:attachment :type])))
                  (throw (ex-info (tr context "mesh-setup-only") {})))
                (swap! (:state context) assoc :playing false)
                (trace-view/show!
                  {:host (:viewport context) :topology-mode topology-mode
                   :image-url (str (.toURI file))
                   :breadcrumb (str "root  ›  " (:bone slot) "  ›  " slot-id "  ›  " (get-in slot [:attachment :name] slot-id))
                   :revise (fn revise-trace [result uvs] (smart-mesh/revise-trace result slot-id uvs))
                   :settings (:trace-settings @(:state context))
                   :tr #(tr context %)
                   :propose (if-not topology-mode
                              (smart-mesh/trace-proposer before (:project-root context) slot-id)
                              (fn existing-topology [_]
                                (let [attachment (:attachment slot)
                                      counts (frequencies (eduction (mapcat (fn [[a b c]] [(vec (sort [a b])) (vec (sort [b c])) (vec (sort [c a]))]))
                                                                    (partitionv 3 (:triangles attachment))))
                                      boundary (coll/into-> counts [] (keep (fn [[edge n]] (when (= 1 n) edge))))]
                                  {:document before
                                   :preview (update attachment :constrained-edges #(coll/into-> (into boundary %) [] (distinct)))
                                   :report {"vertices" (quot (count (:uvs attachment)) 2) "manual" true}})))
                   :apply-result (fn apply-trace [result settings]
                                   (when-not (= before (document context))
                                     (throw (ex-info (tr context "trace-document-changed") {})))
                                   (when-not (= before (:document result))
                                     (commit! context (:document result)))
                                   (swap! (:state context) assoc :trace-settings settings :tool "move" :vertices #{} :vertex 0 :inspector-token nil)
                                   (message! context (str (tr context "vertices") ": " (get-in result [:report "vertices"])
                                                          " · " (tr context "remesh-preserved") " " (get-in result [:report "deform_keys_preserved"] 0)
                                                          " · " (tr context "remesh-boundary") " " (get-in result [:report "outside_vertices"] 0))))})))))

(defn- trace-mesh! [context]
  (open-mesh-preview! context false))

(defn- auto-rig! [context]
  (attempt! context
            (fn open-auto-rig []
              (when-not (= "setup" (:mode @(:state context)))
                (throw (ex-info (tr context "mesh-setup-only") {})))
              (let [before (document context)
                    slot (selected-slot context before)
                    slot-id (:id slot)
                    file (io/file (:project-root context) (string/replace (get-in slot [:attachment :path]) #"^/" ""))]
                (trace-view/show!
                  {:host (:viewport context) :rig-mode true
                   :image-url (str (.toURI file)) :breadcrumb (str slot-id " · " (tr context "auto-rig-tail"))
                   :settings (merge auto-rig/defaults (:trace-settings @(:state context)))
                   :tr #(tr context %) :propose (auto-rig/proposer before (:project-root context) slot-id)
                   :apply-result (fn apply-auto-rig [result _]
                                   (when-not (= before (document context))
                                     (throw (ex-info (tr context "trace-document-changed") {})))
                                   (commit! context (:document result))
                                   (swap! (:state context) assoc :tool "move" :vertices #{} :vertex 0 :inspector-token nil
                                          :selected-kind :bone :selected (peek (:rig-control-ids result))
                                          :selected-bones #{(peek (:rig-control-ids result))} :selected-slots #{} :selected-attachment nil)
                                   (message! context (tr context "auto-rig-complete")))})))))

(defn- finish-import! [context before result]
  (when-not (= before (document context))
    (throw (ex-info "The document changed during import. Retry after saving your edits." {})))
  (commit! context (ensure-animation (:document result)))
  (workspace/resource-sync! (:workspace context))
  (reset! (:images context) {})
  (swap! (:state context) assoc :fitted false :auto-fit true :playing false :time 0.0
         :selected-attachment nil :tree-selection nil :selected-kind :bone :selected (:id (first (:bones (:document result))))
         :animation (:id (first (:animations (:document result))))
         :selected-key nil :selected-keys #{} :vertices #{} :vertex 0 :edge-start nil :inspector-token nil
         :locked-bones #{} :weight-bone nil :weight-picked-bones nil :weight-slot nil :bind-bones nil :physics-scope "constraint")
  (message! context (str (when (get-in result [:document :native-project]) (str (if-let [version (get-in result [:document :native-project :version])] (str "Spine " version) (tr context "native-notice")) " · "))
                         (count (:warnings result)) " · " (tr context "warnings"))))

(defn- import-file! [context ^File file]
  (let [before (document context)
        lower-name (string/lower-case (.getName file))]
    (cond
      (or (string/ends-with? lower-name ".psd")
          (string/ends-with? lower-name ".psb"))
      (background-io! context #(psd/import-file! file (:project-root context))
                      #(finish-import! context before %))

      (or (string/ends-with? lower-name ".dbbin")
          (string/ends-with? lower-name ".dbproj"))
      (background-io! context #(dragonbones/import-file! file (:project-root context))
                      #(finish-import! context before %))

      (string/ends-with? lower-name ".skel")
      (background-io! context #(animation-io/read-skel-file! file (:project-root context))
                      #(finish-import! context before %))

      (not (string/ends-with? lower-name ".spine"))
      (background-io! context
                      (fn import-json-or-dragonbones []
                        (let [parsed (json/read-str (slurp file))]
                          (if (dragonbones/dragonbones-json? parsed)
                            (dragonbones/import-file! file (:project-root context))
                            (animation-io/read-spine-file! file (:project-root context)))))
                      #(finish-import! context before %))

      :else
      (background-io! context #(try (animation-io/read-independent-project! file)
                                    (catch clojure.lang.ExceptionInfo error
                                      (if (= :editor.skeletal-animation-native/unsupported (:type (ex-data error)))
                                        {:smart-mesh-import (smart-mesh/open-project! file (:project-root context))}
                                        (throw error))))
                      (fn [project]
                        (if-let [result (:smart-mesh-import project)]
                          (finish-import! context before result)
                          (let [skeletons (:skeletons project)
                                names (mapv :name skeletons)
                                selected (if (= 1 (count names)) (first names)
                                             (first (dialogs/make-select-list-dialog names (:localization context)
                                                                                     {:title (tr context "select-skeleton")})))]
                            (when selected
                              (background-io! context
                                              (fn import-workspace []
                                                (let [results (mapv #(animation-io/read-independent-skeleton! file (:project-root context) project %) names)
                                                      skeletons (mapv (fn [result] {:name (get-in result [:document :name]) :document (:document result)}) results)]
                                                  {:document (project/assemble skeletons selected) :warnings (coll/into-> results [] (mapcat :warnings))}))
                                              #(finish-import! context before %))))))))))

(defn- switch-workspace! [context transform]
  (attempt! context
            (fn switch-skeleton []
              (let [document (transform (document context))
                    show-peers (:show-workspace-peers @(:state context))]
                (swap! (:state context) assoc :mode "setup" :playing false :mix-enabled false :mix-transition nil :mix-state nil :mixer-enabled false)
                (commit! context document)
                (reset! (:pose-cache context) nil)
                (reset! (:mix-cache context) nil)
                (reset! (:ghost-cache context) nil)
                (reset! (:workspace-cache context) nil)
                ((:stop! (:audio context)))
                (swap! (:state context) assoc :time 0.0 :preview-time 0.0 :animation (:id (first (:animations document)))
                       :selected-attachment nil :tree-selection nil :selected-kind :bone :selected (:id (first (:bones document))) :selected-keys #{} :selected-key nil
                       :vertices #{} :vertex 0 :event-log [] :inspector-token nil :last-document nil :auto-fit (nil? (:editor-view document)) :fitted (boolean (:editor-view document)))
                (swap! (:state context) merge (project/view-settings document)
                       {:show-workspace-peers show-peers :selected-bones #{(:id (first (:bones document)))} :locked-bones #{} :bind-bones nil :weight-bone nil :weight-picked-bones nil :weight-slot nil
                        :mirror-bones "" :selection-groups {} :selection-history [] :selection-index -1 :selection-replay false
                        :selection-box nil :bone-selection-box nil :drag nil :edge-start nil :timeline-pan 0.0 :timeline-zoom 1.0})
                (swap! (:state context) assoc :selection-history [] :selection-index -1)))))

(defn- export-preview! [context destination format width height]
  (let [doc (document context) state @(:state context)
        clip (animation context doc)
        animation (:id clip)
        duration (:duration clip)
        canvas ^Canvas (:canvas context)
        scale (min (/ width (.getWidth canvas)) (/ height (.getHeight canvas)))
        frozen (assoc context :state (atom (assoc state :mode "animate" :playing false :animation animation
                                                  :zoom (* scale (:zoom state)) :pan-x (* scale (:pan-x state)) :pan-y (* scale (:pan-y state))))
                      :pose-cache (atom nil))
        mixer-config (when (:mixer-enabled state) (get-in state [:mixer-state :configuration]))
        mixer-atom (when mixer-config (atom {:state (mixing/create-state doc mixer-config) :last-time 0.0}))
        audio-tracks (when (contains? #{"mp4" "webm"} format)
                       (let [ev-frames (get-in (events/prepare-playback doc) [:animations animation :frames] [])]
                         (coll/into-> ev-frames []
                           (keep (fn [frame]
                                   (when-not (string/blank? (:audio frame))
                                     (try
                                       (when-let [f (audio/resolve-file (:project-root context) doc (:audio frame))]
                                         {:file (.getAbsolutePath ^File f)
                                          :time (double (:time frame 0.0))
                                          :volume (double (:volume frame 1.0))})
                                       (catch Exception _ nil))))))))]
    (background-io! context
                    (fn export-frames []
                      (if (= "atlas" format)
                        (atlas/export! doc (:project-root context) (io/file (:project-root context) destination)
                                       {:page-width width :page-height height :padding 2 :extrude 1
                                        :trim (boolean (:atlas-trim state))
                                        :rotate (boolean (:atlas-rotate state))
                                        :pma (boolean (:atlas-pma state))
                                        :pot (boolean (:atlas-pot state))})
                        (preview-export/export! (io/file (:project-root context) destination)
                                                (cond-> {:format (keyword format) :duration duration :fps (:fps state) :width width :height height :animation animation}
                                                  (pos? (count audio-tracks)) (assoc :audio-tracks audio-tracks))
                                                (fn render-frame [time]
                                                  (swap! (:state frozen) assoc :time time)
                                                  (if mixer-atom
                                                    (let [{m-state :state prev-t :last-time} @mixer-atom
                                                          dt (max 0.0 (- (double time) (double prev-t)))
                                                          sample (mixing/advance-state doc m-state dt)]
                                                      (reset! mixer-atom {:state (:state sample) :last-time time})
                                                      (render/render-image width height (render-slots frozen doc sample (:pose sample))))
                                                    (let [sampled (slots/sample-slots doc animation time)
                                                          result (data/evaluate-pose-with-slots-state doc animation time @(:pose-cache frozen) slots/sample-slots)]
                                                      (reset! (:pose-cache frozen) (:state result))
                                                      (render/render-image width height (render-slots frozen doc sampled (:pose result)))))))))
                    (fn preview-exported [result]
                      (workspace/resource-sync! (:workspace context))
                      (message! context (str (tr context "exported") " " (:directory result)))))))

(defn- save-native-project! [context destination]
  (let [doc (baseline-document context)
        chooser (doto (FileChooser.)
                  (.setTitle (tr context "save-spine"))
                  (.setInitialFileName (str (:name doc) ".spine")))]
    (.add (.getExtensionFilters chooser) (FileChooser$ExtensionFilter. "Spine project" (java.util.ArrayList. ["*.spine"])))
    (when-let [file (if (string/ends-with? (string/lower-case destination) ".spine")
                      (let [file (io/file destination)]
                        (if (.isAbsolute file) file (io/file (:project-root context) destination)))
                      (.showSaveDialog chooser (.getWindow (.getScene ^Node (:root context)))))]
      (background-io! context #(cond
                                 (smart-mesh/requires-cli? doc) (smart-mesh/write-project! doc (:project-root context) file)
                                 (contains? doc :workspace-skeletons) (project/write-native! doc (:project-root context) file)
                                 :else (animation-io/write-independent-project! doc (:project-root context) file))
                      (fn [output]
                        (workspace/resource-sync! (:workspace context))
                        (message! context (str (tr context "exported") " " output)))))))

(defn- set-key! [context]
  (when (or (navigation/single-node? @(:state context))
            (and (:selected @(:state context))
                 (contains? (set transform-properties) (:property @(:state context)))))
    (let [doc (ensure-animation (document context)) bone (selected-bone context doc) state @(:state context)
          slot (selected-slot context doc)]
      (when (or bone (= :event (:selected-kind state)))
        (change! (assoc context :preserve-pending true)
                 (fn [base]
                   (let [preview doc
                         doc (ensure-animation base)]
                     (cond
                       (= "inherit" (:property state))
                       (slots/set-inherit-keyframe doc (:id (animation context doc)) (:id bone) (:time state)
                                                   (:inherit (entity (data/sample-pose preview (:id (animation context doc)) (:time state)) (:id bone)) "normal"))
                       (and slot (:sequence (coll/first-where #(= (:property state) (:property %)) (timeline-tracks context doc))))
                       (let [track (coll/first-where #(= (:property state) (:property %)) (timeline-tracks context doc))
                             sampled (entity (:slots (sampled-slots context preview)) (:id slot))]
                         (attachments/set-sequence-keyframe doc (:id (animation context doc)) (:skin track) (:slot track) (:attachment track)
                                                            {:time (:time state) :index (get-in sampled [:attachment :sequence-index] 0) :mode "hold" :delay (/ 1.0 (:fps state))}))
                       (and slot (= "drawOrder" (:property state)))
                       (slots/set-draw-order-keyframe doc (:id (animation context doc)) (:time state)
                                                      (mapv :id (:slots (sampled-slots context preview))))
                       (and slot (contains? #{"attachment" "rgba" "rgb" "rgba2" "rgb2" "alpha"} (:property state)))
                       (let [sampled (entity (:slots (sampled-slots context preview)) (:id slot))
                             color (:color sampled [1.0 1.0 1.0 1.0])
                             property (:property state)
                             frame (merge {:time (:time state)}
                                          (case property
                                            "attachment" {:name (second (:preview-attachment-key sampled))}
                                            "alpha" {:value (nth color 3)}
                                            {:color (coll/join-to-string "" (mapv #(format "%02x" (Math/round (* 255.0 (double %))))
                                                                                  (subvec color 0 (if (#{"rgb" "rgb2"} property) 3 4))))}))]
                         (slots/set-keyframe doc (:id (animation context doc)) (:id slot) property
                                             (cond-> frame
                                               (#{"rgba2" "rgb2"} property)
                                               (assoc :dark-color (coll/join-to-string "" (mapv #(format "%02x" (Math/round (* 255.0 (double %))))
                                                                                                (or (:dark-color sampled) [0.0 0.0 0.0])))))))
                       (= :event (:selected-kind state))
                       (events/set-keyframe doc (:id (animation context doc))
                                            {:name (or (:event (coll/first-where #(= (:property state) (:property %)) (timeline-tracks context doc)))
                                                       (:selected state))
                                             :time (:time state)})
                       (= :physics (:selected-kind state))
                       (let [constraint (entity (data/sample-physics preview (when (= "animate" (:mode state)) (:id (animation context doc))) (:time state)) (:selected state))
                             id (if (= "global" (:physics-scope state)) "" (:id constraint))
                             property (if (contains? (set (conj physics/animated-properties "reset")) (:property state)) (:property state) "mix")
                             track (coll/first-where #(and (= id (:physics %)) (= property (:property %))) (:physics-tracks (animation context doc)))]
                         (if (= "reset" property)
                           (data/set-physics-reset-keyframe doc (:id (animation context doc)) id (:time state))
                           (data/set-physics-keyframe doc (:id (animation context doc)) id property (:time state) (get constraint (keyword property))
                                                      (interpolation-at (:keys track) (:time state) (:interpolation state)))))
                       (= :path (:selected-kind state))
                       (let [constraint (entity (data/sample-paths preview (when (= "animate" (:mode state)) (:id (animation context doc))) (:time state)) (:selected state))
                             property (if (#{"position" "spacing" "mix-rotate" "mix-x" "mix-y"} (:property state)) (:property state) "position")]
                         (data/set-path-keyframe doc (:id (animation context doc)) (:id constraint) property (:time state) (get constraint (keyword property))
                                                 (interpolation-at (:keys (coll/first-where #(and (= (:id constraint) (:path %)) (= property (:property %))) (:path-tracks (animation context doc))))
                                                                   (:time state) (:interpolation state))))
                       (= :transform (:selected-kind state))
                       (let [constraint (entity (data/sample-transforms preview (when (= "animate" (:mode state)) (:id (animation context doc))) (:time state)) (:selected state))
                             property (if (string/starts-with? (:property state) "mix-") (:property state) "mix-rotate")]
                         (data/set-transform-keyframe doc (:id (animation context doc)) (:id constraint) property (:time state)
                                                      (get constraint (keyword property))
                                                      (interpolation-at (:keys (coll/first-where #(and (= (:id constraint) (:transform %)) (= property (:property %))) (:transform-tracks (animation context doc))))
                                                                        (:time state) (:interpolation state))))
                       (= :ik (:selected-kind state))
                       (let [ik (entity (if (= "animate" (:mode state))
                                          (data/sample-ik preview (:id (animation context doc)) (:time state)) (:ik doc)) (:selected state))
                             track (coll/first-where #(= (:id ik) (:ik %)) (:ik-tracks (animation context doc)))
                             softness (= "IK softness" (:property state))
                             keys (cond->> (:keys track)
                                    softness (mapv #(assoc % :interpolation (:softness-interpolation % "linear") :curve (:softness-curve %))))
                             interpolation (interpolation-at keys (:time state) (:interpolation state))]
                         (if softness
                           (data/set-ik-softness-keyframe doc (:id (animation context doc)) (:id ik) (:time state) (:softness ik) interpolation)
                           (data/set-ik-keyframe-values doc (:id (animation context doc)) (:id ik) (:time state)
                                                        (select-keys ik [:mix :bend-positive :compress :stretch]) interpolation)))
                       (and (or (mesh-manipulator context doc) (#{"mesh" "path"} (:tool state)))
                            (#{"mesh" "path" "boundingbox" "clipping"} (get-in slot [:attachment :type])))
                       (do
                         (when-not (editable-preview-attachment context doc)
                           (throw (ex-info (tr context "preview-attachment-readonly") {})))
                         (slots/set-deform-keyframe preview (:id (animation context preview)) (:id slot) (:time state)
                                                    (or (when (= "animate" (:mode state))
                                                          (get (:deforms (sampled-slots context preview)) (:id slot)))
                                                        (vec (repeat (data/deform-size (:attachment slot)) 0.0)))
                                                    (interpolation-at (:keys (slots/deform-track preview (:id (animation context preview)) (:id slot) (:time state))) (:time state) (:interpolation state))))
                       :else
                       (let [ids (transform-selection context preview bone)
                             sampled-bones (if (= "animate" (:mode state))
                                             (data/sample-pose preview (:id (animation context preview)) (:time state))
                                             (:bones preview))]
                         (reduce (fn [result id]
                                   (change-bone-value (assoc context :state (atom (assoc state :mode "animate"))) result id
                                                      (:property state) (get (entity sampled-bones id) (keyword (:property state)) 0.0)))
                                 doc (sort ids)))))))))))

(defn- key-properties! [context properties]
  (let [property (:property @(:state context))
        doc (document context)
        primary (selected-bone context doc)
        ids (when primary (transform-selection context doc primary))
        baseline (baseline-document context)
        before (when (> (count ids) 1) (pose context baseline))
        after (when (> (count ids) 1) (pose context doc))
        properties (coll/into-> transform-properties (vec properties)
                     (comp (remove (set properties))
                           (filter (fn [property]
                                     (coll/any? (fn [id]
                                                  (not= (get (entity before id) (keyword property))
                                                        (get (entity after id) (keyword property)))) ids)))))
        context (assoc context :operation-sequence (gensym "skeletal-keys"))]
    (try
      (if (mesh-manipulator context doc)
        (do (swap! (:state context) assoc :property "deform")
            (set-key! context))
        (doseq [property properties]
          (swap! (:state context) assoc :property property)
          (set-key! context)))
      (finally (swap! (:state context) assoc :property property)))))

(defn- delete-single-key! [context]
  (let [doc (document context) bone (selected-bone context doc) state @(:state context)
        slot (selected-slot context doc)
        [property time] (or (:selected-key state) [(:property state) (:time state)])]
    (when (or bone (= :event (:selected-kind state)))
      (change! context
               #(case (:selected-kind state)
                  :event (events/remove-keyframe % (:id (animation context doc))
                                                 (or (:event (coll/first-where (fn [track] (= property (:property track))) (timeline-tracks context doc)))
                                                     (:selected state)) time)
                  :physics (data/remove-physics-keyframe % (:id (animation context doc))
                                                         (if (= "global" (:physics-scope state)) "" (:selected state)) property time)
                  :path (data/remove-path-keyframe % (:id (animation context doc)) (:selected state) property time)
                  :transform (data/remove-transform-keyframe % (:id (animation context doc)) (:selected state) property time)
                  (case property
                    "drawOrder" (slots/remove-draw-order-keyframe % (:id (animation context doc)) time)
                    ("attachment" "rgba" "rgb" "rgba2" "rgb2" "alpha") (slots/remove-keyframe % (:id (animation context doc)) (:id slot) property time)
                    "deform" (data/remove-deform-keyframe % (:id (animation context doc)) (:id slot) time)
                    ("IK mix" "IK softness") (data/remove-ik-keyframe % (:id (animation context doc)) (:selected state) time)
                    (data/remove-keyframe % (:id (animation context doc)) (:id bone) property time)))))))

(defn- delete-key! [context]
  (if (pos? (count (selected-key-refs context (document context))))
    (batch-keys! context timeline/delete-keys nil)
    (let [doc (document context) state @(:state context)
          track (coll/first-where #(= (:property state) (:property %)) (timeline-tracks context doc))]
      (cond
        (or (:inherit track) (:deform-target track))
        (when-let [key (coll/first-where #(== (:time state) (:time %)) (:keys track))]
          (change! context #(timeline/delete-keys % (:id (animation context %)) [(key-ref track key)])))
        (:sequence track)
        (change! context #(attachments/remove-sequence-keyframe % (:id (animation context %)) (:skin track) (:slot track) (:attachment track) (:time state)))
        :else (delete-single-key! context)))))

(defn- set-curve! [context interpolation]
  (swap! (:state context) assoc :interpolation (if (= "bezier" interpolation) "linear" interpolation))
  (let [doc (document context)
        [property time] (:selected-key @(:state context))
        track (coll/first-where #(= property (navigation/channel-id %)) (timeline-tracks context doc))
        property (:property track)
        key (coll/first-where #(= time (:time %)) (:keys track))
        next-key (coll/first-where #(> (:time %) (double (or time 0.0))) (:keys track))]
    (when (and key (not (or (:inherit track) (:sequence track) (:event track) (:slot-animation track) (:draw-order track))) (not= "reset" property))
      (change! context
               (fn [d]
                 (let [curve (if (and (= "bezier" interpolation) next-key)
                               (let [t0 (:time key) t1 (:time next-key)
                                     v0 (case property "deform" 0.0 "IK mix" (:mix key) (:value key))
                                     v1 (case property "deform" 1.0 "IK mix" (:mix next-key) (:value next-key))]
                                 {:type "bezier" :curve [(+ t0 (* (- t1 t0) 0.33)) v0
                                                         (+ t0 (* (- t1 t0) 0.67)) v1]})
                               (if (= "bezier" interpolation) "linear" interpolation))]
                   (cond
                     (:physics track) (data/set-physics-keyframe d (:id (animation context d)) (:physics track) property time (:value key) curve)
                     (:path track) (data/set-path-keyframe d (:id (animation context d)) (:path track) property time (:value key) curve)
                     (:transform track)
                     (data/set-transform-keyframe d (:id (animation context d)) (:transform track) property time (:value key) curve)
                     :else (case property
                             "IK softness" (data/set-ik-softness-keyframe d (:id (animation context d)) (:ik track) time (:value key) curve)
                             "IK mix" (data/set-ik-keyframe d (:id (animation context d)) (:ik track) time (:mix key) (:bend-positive key) curve)
                             "deform" (slots/set-deform-track-keyframe d (:id (animation context d)) track time (:vertices key) curve)
                             (data/set-keyframe d (:id (animation context d)) (:bone track) property time (:value key) curve)))))))))

(defn- curve-state [context]
  (let [doc (baseline-document context)
        state @(:state context)
        [property time] (or (:selected-key state) [(:property state) nil])
        track (coll/first-where #(= property (navigation/channel-id %)) (timeline-tracks context doc))
        property (:property track)
        keys (if (or (:inherit track) (:sequence track) (:event track) (:slot-animation track) (:draw-order track)) [] (case property ("deform" "reset") [] "IK mix" (mapv #(assoc % :value (:mix %)) (:keys track)) (vec (:keys track))))]
    {:active-ref (:selected-key state)
     :selection-token [(:animation state) (if (:graph-lock state) (:graph-locked-channels state)
                                              (select-keys state [:selected-kind :selected :selected-bones :selected-slots :selected-attachment :tree-selection]))]
     :external-ruler true
     :shift (:graph-shift state)
     :offset (:graph-offset state)
     :stored-channels (get-in state [:graph-stored (:animation state) :channels])
     :selected-refs (coll/into-> (timeline-tracks context doc) #{}
                      (mapcat (fn [track]
                                (coll/into-> (:keys track) []
                                  (keep (fn [key] (when (contains? (:selected-keys state) (key-ref track key))
                                                    [(navigation/channel-id track) (:time key)])))))))
     :animation-name (:id (animation context doc)) :entity-name (if (navigation/single-node? state) (:selected state) (tr context "all-nodes")) :fps (:fps state)
     :labels (into (coll/into-> ["linear" "stepped" "bezier" "smooth" "flat" "ease-in" "ease-out" "frame" "auto" "filter"
                                 "preset" "tangent-mode"
                                 "x" "y" "rotation" "scale-x" "scale-y" "shear-x" "shear-y"] {}
                     (map (fn [id] [id (tr context (str "curve-" id))])))
                   (mapv (fn [track] [(navigation/channel-id track) (track-title context track)]) (timeline-tracks context doc)))
     :channels (let [anim-id (:id (animation context doc))
                     base-channels
                     (coll/into-> (timeline-tracks context doc) []
                       (keep (fn [track]
                               (when (pos? (count (:keys track)))
                                 (let [property (:property track)
                                       slot (entity (:slots doc) (:slot track))
                                       discrete (or (:inherit track) (:sequence track) (:event track) (:slot-animation track) (:draw-order track)
                                                    (contains? #{"deform" "reset"} property))]
                                   {:property (navigation/channel-id track)
                                    :property-name property
                                    :label (if discrete (track-title context track) (tr context (str "curve-" property)))
                                    :discrete (boolean discrete)
                                    :owner (or (:bone track) (:bone slot) (:slot track) (:ik track) (:path track) (:transform track) (:physics track) "")
                                    :keys (if (= "IK mix" property) (mapv #(assoc % :value (:mix %)) (:keys track)) (:keys track))})))))
                     slot-ids (cond-> (coll/into-> (timeline-tracks context doc) #{} (keep :slot))
                                (= :slot (:selected-kind state)) (conj (:selected state)))
                     color-channels (when anim-id
                                      (coll/into-> (sort slot-ids) []
                                        (mapcat #(curve-view/slot-color-channels doc anim-id %))))]
                 (into base-channels color-channels))
     :keys keys :duration (or (:duration (animation context doc)) 1.0)
     :time (:time state) :selected-time (or time (:time (first keys)))}))

(defn- update-slot-color-curve [doc animation-id channel-id key-time curve]
  (let [sep (string/last-index-of (str channel-id) ":")
        slot-id (when sep (subs channel-id 0 sep))
        ch-id (when sep (subs channel-id (inc sep)))
        ch-meta (get {"color-r" {:tracks ["rgba" "rgb"] :index 0}
                      "color-g" {:tracks ["rgba" "rgb"] :index 1}
                      "color-b" {:tracks ["rgba" "rgb"] :index 2}
                      "color-a" {:tracks ["rgba" "alpha"] :index 3}
                      "light-r" {:tracks ["rgba2" "rgb2"] :index 0}
                      "light-g" {:tracks ["rgba2" "rgb2"] :index 1}
                      "light-b" {:tracks ["rgba2" "rgb2"] :index 2}
                      "light-a" {:tracks ["rgba2"] :index 3}
                      "dark-r" {:tracks ["rgba2" "rgb2"] :index 4}
                      "dark-g" {:tracks ["rgba2" "rgb2"] :index 5}
                      "dark-b" {:tracks ["rgba2" "rgb2"] :index 6}}
                     ch-id)]
    (if-not (and slot-id ch-meta (:spine-source doc))
      doc
      (let [src (json/read-str (:spine-source doc))
            slot-tracks (get-in src ["animations" animation-id "slots" slot-id])
            track-key (coll/first-where #(coll/not-empty (get slot-tracks %)) (:tracks ch-meta))]
        (if-not track-key
          doc
          (let [ch-count (case track-key "rgba" 4 "rgb" 3 "alpha" 1 "rgba2" 7 "rgb2" 6 1)
                ch-idx (if (= track-key "alpha") 0 (:index ch-meta))
                frames (get slot-tracks track-key)
                updated-frames
                (mapv (fn [idx frame]
                        (if (not (< (abs (- (double (get frame "time" 0.0)) (double key-time))) 1.0e-5))
                          frame
                          (cond
                            (= "stepped" curve) (assoc frame "curve" "stepped")
                            (= "linear" curve) (dissoc frame "curve")
                            (vector? curve)
                            (let [next-frame (get frames (inc idx))
                                  t0 (double (get frame "time" 0.0))
                                  t1 (double (get next-frame "time" (+ t0 1.0)))
                                  existing (get frame "curve")
                                  base-vec (if (and (vector? existing) (= (* 4 ch-count) (count existing)))
                                             existing
                                             (vec (mapcat (fn [_] [(+ t0 (/ (- t1 t0) 3.0)) 0.5
                                                                   (+ t0 (* 2.0 (/ (- t1 t0) 3.0))) 0.5])
                                                          (range ch-count))))
                                  offset (* 4 ch-idx)]
                              (assoc frame "curve"
                                     (-> base-vec
                                         (assoc offset (double (nth curve 0))
                                                (+ offset 1) (double (nth curve 1))
                                                (+ offset 2) (double (nth curve 2))
                                                (+ offset 3) (double (nth curve 3))))))
                            :else frame)))
                      (range (count frames)) frames)]
            (assoc doc :spine-source (json/write-str (assoc-in src ["animations" animation-id "slots" slot-id track-key] updated-frames) :escape-slash false))))))))

(defn- update-curve [context doc key curve]
  (let [state @(:state context)
        [raw-property _] (if-let [track (:track key)] [track nil] (or (:selected-key state) [(:property state) nil]))
        track (coll/first-where #(= raw-property (navigation/channel-id %)) (timeline-tracks context doc))
        property (:property track)
        id (:id (animation context doc))]
    (cond
      (nil? track) (update-slot-color-curve doc id raw-property (:time key) curve)
      (:physics track) (data/set-physics-keyframe doc id (:physics track) property (:time key) (:value key) (if (vector? curve) {:type "bezier" :curve curve} curve))
      (:path track) (data/set-path-keyframe doc id (:path track) property (:time key) (:value key) (if (vector? curve) {:type "bezier" :curve curve} curve))
      (:transform track) (data/set-transform-keyframe doc id (:transform track) property (:time key) (:value key) (if (vector? curve) {:type "bezier" :curve curve} curve))
      (= "IK softness" property)
      (data/set-ik-softness-keyframe doc id (:ik track) (:time key) (:value key) (if (vector? curve) {:type "bezier" :curve curve} curve))
      (= "IK mix" property)
      (data/set-ik-keyframe doc id (:ik track) (:time key) (:mix key) (:bend-positive key) (if (vector? curve) {:type "bezier" :curve curve} curve))
      :else (data/set-keyframe doc id (:bone track) property (:time key) (:value key) (if (vector? curve) {:type "bezier" :curve curve} curve)))))

(defn- commit-curves! [context changes]
  (change! context (fn update-curves [doc]
                     (reduce (fn [doc {:keys [key curve]}] (update-curve context doc key curve)) doc changes))))

(defn- move-curve-keys! [context changes]
  (change! context
           (fn move-graph-keys [doc]
             (let [id (:id (animation context doc))
                   tracks (timeline-tracks context doc)
                   refs (mapv (fn [{:keys [key]}]
                                (key-ref (coll/first-where #(= (:track key) (navigation/channel-id %)) tracks) key)) changes)
                   dt (- (:time (first changes)) (get-in changes [0 :key :time]))
                   offset (:graph-offset @(:state context))
                   channel-ids (coll/into-> changes #{} (map (comp :track :key)))
                   identities (coll/into-> tracks #{} (filter #(contains? channel-ids (navigation/channel-id %)))
                                (map #(select-keys % [:bone :property])))
                   _ (when (and offset (coll/any? #(and (contains? channel-ids (navigation/channel-id %)) (nil? (:bone %))) tracks))
                       (throw (ex-info (tr context "offset-bone-curves") {})))
                   moved (if offset
                           (update doc :animations
                                   (fn [clips]
                                     (mapv (fn [clip]
                                             (if (not= id (:id clip)) clip
                                                 (update clip :tracks
                                                         (fn [tracks]
                                                           (mapv (fn [track]
                                                                   (if (contains? identities (select-keys track [:bone :property]))
                                                                     (update track :keys graph-edit/offset-loop (:duration clip) dt) track)) tracks))))) clips)))
                           (timeline/move-keys doc id refs dt {}))]
               (if offset moved
                   (reduce (fn [result {:keys [key time value]}]
                             (let [track (coll/first-where #(= (:track key) (navigation/channel-id %)) (timeline-tracks context result))
                                   moved-key (coll/first-where #(== time (:time %)) (:keys track))
                                   dv (- value (:value key))
                                   curve (when (= "bezier" (:interpolation moved-key))
                                           (-> (:curve moved-key) (update 1 + dv) (update 3 + dv)))
                                   key (assoc moved-key :track (:track key) :value value :mix value)]
                               (update-curve context result key (or curve (:interpolation moved-key) "linear"))))
                           moved changes))))))

(defn- make-curve-view [context]
  (let [state (:state (context))]
    (curve-view/make-multichannel-batch-view
      (fn read-graph []
        (assoc (curve-state (context))
          :on-edit-keys! (fn move-graph-keys [changes] (attempt! (context) #(move-curve-keys! (context) changes)))
          :on-time! (fn scrub-graph [time]
                      (swap! state assoc :time time :preview-time time :playing false :mode "animate"))
          :on-selection! (fn select-graph-keys [refs active]
                           (let [tracks (timeline-tracks (context) (document (context)))
                                 selected (coll/into-> tracks #{}
                                            (mapcat (fn [track]
                                                      (coll/into-> (:keys track) []
                                                        (keep (fn [key] (when (contains? refs [(navigation/channel-id track) (:time key)])
                                                                          (key-ref track key))))))))]
                             (swap! state assoc :selected-key active :selected-keys selected)))))
      #(commit-curves! (context) %))))

(defn- add-physics! [context]
  (setup-change! context
                 (fn [doc]
                   (let [bone (selected-bone context doc)
                         id (unique-id (:physics doc) "physics")]
                     (when-not bone (throw (ex-info (tr context "select-bone-first") {})))
                     (set-selection! context :physics id)
                     (data/add-physics doc {:id id :bone (:id bone) :x 1.0 :y 1.0 :rotate 1.0})))))

(defn- add-ik! [context]
  (attempt! context
            (fn begin-ik []
              (let [doc (document context) state @(:state context)
                    selected (or (coll/not-empty (:selected-bones state)) #{(:id (selected-bone context doc))})
                    bones (filterv #(contains? selected (:id %)) (:bones doc))
                    ordered (if (and (= 2 (count bones)) (= (:id (second bones)) (:parent (first bones))))
                              (vec (rseq bones)) bones)]
                (when-not (= "setup" (:mode state))
                  (throw (ex-info (tr context "ik-setup-only") {})))
                (when-not (and (<= 1 (count ordered) 2) (:parent (first ordered))
                               (or (= 1 (count ordered))
                                   (and (= (:id (first ordered)) (:parent (second ordered)))
                                        (coll/every? #(= "normal" (:inherit % "normal")) ordered))))
                  (throw (ex-info (tr context "ik-select-chain") {})))
                (swap! (:state context) dissoc :binding :draft :drag)
                (swap! (:state context) assoc :ik-pick {:document doc :bones (mapv :id ordered)}
                       :playing false :tool "move" :inspector-token nil)
                :choose-target)))
  (when (:ik-pick @(:state context)) (message! context (tr context "ik-pick-target"))))

(defn- add-transform! [context]
  (setup-change! context
                 (fn [doc]
                   (let [bone (or (selected-bone context doc) (first (:bones doc)))
                         target (unique-id (:bones doc) "target")
                         id (unique-id (:transform doc) "transform")
                         [x y] (point (get (data/world-transforms (:bones doc)) (:id bone)) [0.0 0.0])
                         order (inc (reduce max -1 (into [] (map #(get % :order 0)) (into (into (into (:ik doc) (:transform doc)) (:path doc)) (:physics doc)))))]
                     (set-selection! context :transform id)
                     (-> (data/add-bone doc {:id target :x (+ x 50.0) :y (+ y 50.0) :length 30.0})
                         (data/add-transform {:id id :bones [(:id bone)] :target target :order order}))))))

(defn- add-path! [context]
  (setup-change! context
                 (fn [doc]
                   (let [bone (or (selected-bone context doc) (first (:bones doc)))
                         guide (unique-id (:bones doc) "pathGuide")
                         slot-id (unique-id (:slots doc) "pathSlot")
                         id (unique-id (:path doc) "path")
                         order (inc (reduce max -1 (mapv #(get % :order 0) (into (into (into (into (:ik doc) (:transform doc)) (:path doc)) (:physics doc)) (:path doc)))))
                         attachment {:type "path" :name "curve" :vertices [-40.0 0.0 0.0 0.0 40.0 90.0 100.0 90.0 140.0 0.0 180.0 0.0]
                                     :closed false :constant-speed true :lengths [200.0] :color [1.0 0.5 0.0 1.0]}]
                     (set-selection! context :path id)
                     (-> (data/add-bone doc {:id guide :length 0.0})
                         (data/add-slot {:id slot-id :bone guide :attachment attachment})
                         (data/add-path {:id id :bones [(:id bone)] :target slot-id :order order}))))))

(defn- mixer-command! [context command]
  (attempt! context
            (fn edit-mixer []
              (let [doc (document context) state @(:state context)
                    base (if (and (:mixer-enabled state) (= doc (get-in state [:mixer-state :document])))
                           (:mixer-state state)
                           (mixing/create-state doc {:tracks [{:animation (:id (animation context doc)) :loop (:loop state)}]
                                                     :default-mix (:mix-duration state 0.25)}))
                    start-time (max 0.0 (:preview-time state (:time state 0.0)))
                    base (if (or (:mixer-enabled state) (zero? start-time)) base
                             (:state (mixing/seek-state doc base start-time)))
                    index (long (:mixer-index state 1))
                    mask-bones (coll/into-> (string/split (str (or (:mixer-bone-mask state) "")) #",") []
                                 (map string/trim)
                                 (remove string/blank?))
                    entry (cond-> {:animation (or (:mix-overlay state) (:id (animation context doc)))
                                   :alpha (:mix-alpha state 1.0) :loop (:loop state) :blend (keyword (:mixer-blend state "replace"))
                                   :reverse (:mixer-reverse state false) :hold-previous (:mixer-hold state false)
                                   :shortest-rotation (:mixer-shortest state false)
                                   :animation-start (:mixer-start state 0.0)
                                   :animation-end (or (:mixer-end state)
                                                      (:duration (entity (:animations doc) (or (:mix-overlay state) (:id (animation context doc))))))
                                   :time-scale (:mixer-speed state 1.0) :mix-duration (:mix-duration state 0.25) :delay (:mixer-delay state 0.0)}
                            (pos? (count mask-bones))
                            (assoc :bone-mask mask-bones
                                   :include-descendants (boolean (:mixer-include-descendants state true))))
                    updated (case command
                              :set (mixing/set-track doc base index entry)
                              :queue (mixing/queue-track doc base index entry)
                              :clear (mixing/clear-track base index)
                              :fade (mixing/set-track doc base index {:empty true :mix-duration (:mix-duration state 0.25)}))
                    sample (mixing/advance-state doc updated 0.0)]
                (swap! (:state context) assoc :mixer-enabled true :mix-enabled false :mix-transition nil
                       :mixer-state (:state sample) :mixer-sample sample :mixer-pending-events (into (if (:mixer-enabled state) (:mixer-pending-events state []) []) (:events sample)) :mixer-clock-initialized true
                       :preview-time (:time (:state sample)) :last-clock nil :mode "animate")))))

(defn- refresh-mode-layout! [context]
  (when-let [root (:root context)]
    (doseq [^Node node (ui/user-data root ::setup-controls)]
      (.setDisable node (= "animate" (:mode @(:state context))))))
  (when-let [^SplitPane split (:layout-split context)]
    (let [animate (= "animate" (:mode @(:state context)))
          items (.getItems split)
          showing (= 2 (.size items))]
      (when (not= animate showing)
        (if-not animate
          (do (swap! (:state context) assoc :animation-divider (aget (.getDividerPositions split) 0))
              (.remove items (:animation-dock context)))
          (do (.add items (:animation-dock context))
              (.setDividerPositions split (double-array [(:animation-divider @(:state context) 0.67)]))))))))

(defn- refresh-weight-dock! [context]
  ;; Remove a legacy dock during reload. Weights now belong to the inspector.
  (when-let [scroll (:inspector-scroll context)]
    (.setFitToHeight ^ScrollPane scroll (= :weights (:rigging-panel @(:state context)))))
  (let [state @(:state context)]
    (when (and (= :weights (:rigging-panel state)) (= :bone (:selected-kind state))
               (not (:binding state))
               (= "mesh" (get-in (entity (:slots (document context)) (:weight-slot state)) [:attachment :type])))
      (select-weight-bones! context (vec (or (coll/not-empty (:selected-bones state)) #{(:selected state)})))))
  (when-let [dock (ui/user-data (:root context) ::weight-dock)]
    (when-let [parent (loop [node (.getParent ^Node (:panel dock))]
                        (when node (if (instance? SplitPane node) node (recur (.getParent ^Node node)))))]
      (when (instance? SplitPane parent)
        (.remove (.getItems ^SplitPane parent) (:panel dock))
        (.setDividerPositions ^SplitPane parent (double-array (or (ui/user-data (:root context) ::weight-dividers) [0.6 0.79]))))))
  (when-let [details (.lookup ^Node (:root context) "#skeletal-details")]
    (.setManaged details false)
    (.setVisible details false)))

(defn- refresh-tree-selection! [context]
  (let [state @(:state context)
        token (select-keys state [:selected-kind :selected :selected-bones :selected-slots :selected-attachment :tree-selection])]
    (when (not= token (:tree-selection-token state))
      (let [kind (:selected-kind state)
            items (if-let [selection (:tree-selection state)]
                    selection
                    (if-let [attachment (:selected-attachment state)]
                      [[:attachment attachment]]
                      (if (#{:bone :slot} kind)
                        (into (mapv #(vector :bone %) (:selected-bones state))
                              (mapv #(vector :slot %) (:selected-slots state)))
                        [[kind (:selected state)]])))
            tree ^TreeView (:tree context)
            model (.getSelectionModel tree)]
        (swap! (:state context) assoc :refreshing true)
        (when-not (= (set items) (coll/into-> (.getSelectedItems model) #{} (map #(tree-entry-key (.getValue ^TreeItem %)))))
          (.clearSelection model)
          (doseq [key items :let [item ^TreeItem (get (:tree-items state) key)] :when item]
            (when-not (:tree-locked state)
              (loop [parent (.getParent item)]
                (when parent (.setExpanded parent true) (recur (.getParent parent)))))
            (.select model item))
          (when-not (:tree-locked state)
            (when-let [item (get (:tree-items state)
                                 (or (coll/first-where #(= [kind (:selected state)] (subvec % 0 2)) items)
                                     (first items)))]
              (.scrollTo tree (.getRow tree item)))))
        (swap! (:state context) assoc :refreshing false :tree-selection-token token)))))

(defn- refresh-resource! [context elapsed]
  (flush-drag-input! context)
  (refresh-mode-layout! context)
  (refresh-weight-dock! context)
  (let [state @(:state context)
        baseline (baseline-document context)
        pending (or (:pending-pose state) (:discarded-pose state))]
    (when (and pending (not= baseline (:baseline pending)))
      (swap! (:state context) dissoc :pending-pose :discarded-pose :pose-undo :pose-redo)))
  (repair-selection! context (document context))
  (let [doc (document context) state @(:state context)
        animation (animation context doc)
        duration (double (or (:duration animation) 1.0))
        doc-changed (not= doc (:last-document state))
        animation-changed (not= (:id animation) (:last-animation state))
        tree-order (mapv :id (:slots (sampled-slots context doc)))
        preview-attachment (when (= :slot (:selected-kind state))
                             (select-keys (entity (:slots (sampled-slots context doc)) (:selected state))
                                          [:preview-attachment-key :preview-editable-attachment]))
        inspector-token [doc preview-attachment (:tree-selection state) (:selected-attachment state) (:selected-kind state) (:selected state) (:vertex state) (:vertices state) (:weight-bone state) (:weight-bones state) (:weight-picked-bones state) (:mesh-mode state) (:brush-mode state) (:auto-key state) (:weight-clipboard state) (:rigging-panel state) (:binding state) (:locked-bones state) (:lattice-enabled state) (:lattice-cols state) (:lattice-rows state) (:mode state) (:animation state) (when-not (:playing state) (:time state))]]
    (when (and (nil? (:drag state)) (not= doc (:compatibility-document state)))
      (let [issues (coll/into-> (project/documents doc) [] (mapcat #(animation-io/export-compatibility (:document %))))]
        (swap! (:state context) assoc :export-compatibility issues :compatibility-document doc)
        (when-let [^Label status (:export-compatibility-label context)]
          (.setText status (coll/join-to-string "\n" (coll/into-> issues [] (map :code) (distinct) (map #(tr context (case % :default-material-dark "compat-default-dark")))))))))
    (when-let [^Label breadcrumb (:selection-path context)]
      (let [slot (when (= :slot (:selected-kind state)) (selected-slot context doc))
            bone-id (if slot (:bone slot) (when (= :bone (:selected-kind state)) (:selected state)))
            path (loop [id bone-id parts (if slot (list (:id slot)) '())]
                   (if-let [bone (entity (:bones doc) id)]
                     (recur (:parent bone) (conj parts (:id bone)))
                     parts))]
        (.setText breadcrumb (coll/join-to-string "  ›  " path))))
    (when (and doc-changed (> (:time state) duration))
      (swap! (:state context) assoc :time duration))
    (when (or doc-changed (and (:audio-playing state) (not (:playing state)))
              (not= (:time state) (:playback-time state (:time state)))
              (not= (:animation state) (:event-animation state (:animation state))))
      ((:stop! (:audio context)))
      (swap! (:state context) assoc :audio-playing false))
    (swap! (:state context) (if (:mixer-enabled state) playback/advance-mixer playback/advance) doc elapsed)
    (doseq [frame (:frame-events @(:state context))] ((:play! (:audio context)) doc frame))
    (swap! (:state context) assoc :audio-playing (:playing @(:state context)))
    (when doc-changed
      (let [refreshing (:refreshing @(:state context))]
        (swap! (:state context) assoc :refreshing true)
        (when-let [control (:workspace-choice context)]
          (.setAll (.getItems ^ComboBox control) ^java.util.Collection (mapv :name (project/documents doc)))
          (.setValue ^ComboBox control (:name doc)))
        (when-let [field (:workspace-name context)] (.setText ^TextField field (:name doc)))
        (swap! (:state context) assoc :refreshing refreshing)))
    (when-not (= (:event-log @(:state context)) (:displayed-event-log @(:state context)))
      (.setAll (.getItems ^ListView (:event-log context)) ^java.util.Collection
               (mapv (fn [frame]
                       (format "T%d  %.3f s  %s   int: %s   float: %s   %s"
                               (long (inc (:track frame 0))) (double (:time frame)) (:name frame) (:int frame) (:float frame) (:string frame)))
                     (reverse (:event-log @(:state context)))))
      (swap! (:state context) assoc :displayed-event-log (:event-log @(:state context))))
    (when (and (or doc-changed animation-changed (not= doc (:tree-document state))
                   (not= tree-order (:tree-draw-order state))) (nil? (:drag state)))
      (let [structure (tree-structure context doc)]
        (when (not= structure (:tree-structure state))
          (refresh-tree! context doc)
          (swap! (:state context) assoc :tree-structure structure :tree-selection-token nil)))
      (swap! (:state context) assoc :tree-document doc :tree-draw-order tree-order)
      (let [^ComboBox combo (:animation-choice context) ids (mapv :id (:animations doc))]
        (swap! (:state context) assoc :refreshing true)
        (.setAll (.getItems combo) ^java.util.Collection ids)
        (.setValue combo (:id animation))
        (.setAll (.getItems ^ComboBox (:mix-overlay-choice context)) ^java.util.Collection ids)
        (.setValue ^ComboBox (:mix-overlay-choice context) (:mix-overlay @(:state context)))
        (.setAll (.getItems ^ComboBox (:skin-choice context)) ^java.util.Collection (data/skin-names doc))
        (.setValue ^ComboBox (:skin-choice context) (get doc :active-skin "default"))
        (refresh-number-field! (:duration-field context) duration)
        (swap! (:state context) assoc :refreshing false :animation (:id animation))))
    (when (and (or doc-changed animation-changed) (nil? (:drag state)))
      (refresh-number-field! (:duration-field context) duration)
      (.setText ^TextField (:clip-name-field context) (or (:id animation) "")))
    (.setDisable ^VBox (:inspector context)
                 (and (= "animate" (:mode state)) (boolean (or (:mixer-enabled state) (:mix-enabled state) (:mix-transition state)))))
    (refresh-tree-selection! context)
    (when (and (not= inspector-token (:inspector-token state)) (nil? (:drag state))
               ;; During continuous seeking, rebuild on the first stationary
               ;; frame. Selection and attachment edits remain immediate.
               (or (not= (pop inspector-token) (:inspector-context-token state))
                   (= (:time state) (:inspector-sample-time state)))
               ;; Preserve open pickers while preview updates the document.
               (coll/not-any? #(.isShowing ^javafx.scene.control.ComboBoxBase %)
                              (.lookupAll ^VBox (:inspector context) ".combo-box-base")))
      (.setAll (.getChildren ^VBox (:inspector context)) ^java.util.Collection (entity-inspector context doc))
      (swap! (:state context) assoc :inspector-token inspector-token :inspector-context-token (pop inspector-token)))
    (let [^Canvas canvas (:canvas context) ^StackPane viewport (:viewport context)
          width (max 1.0 (.getWidth viewport)) height (max 1.0 (.getHeight viewport))]
      (when (or (not= width (.getWidth canvas)) (not= height (.getHeight canvas)))
        (.setWidth canvas width) (.setHeight canvas height)
        (.setWidth ^Canvas (:background context) width) (.setHeight ^Canvas (:background context) height)
        (when (not= false (:auto-fit state)) (fit! context) (swap! (:state context) assoc :fitted true)))
      (when-not (:fitted @(:state context))
        (fit! context)
        (swap! (:state context) assoc :fitted true)))
    (let [^Canvas timeline (:timeline context) ^StackPane pane (:timeline-pane context)]
      (.setWidth timeline (max 1.0 (.getWidth pane)))
      (when (and (not (:timeline-fitted @(:state context))) (> (.getWidth pane) 200.0))
        (swap! (:state context) assoc :timeline-fitted true :timeline-pan 0.0
               :timeline-zoom (max 0.1 (min 20.0 (/ (- (.getWidth pane) 200.0) (* 120.0 (max 0.001 duration)))))))
      (.setMinHeight pane (+ 77.0 (* 23.0 (count (timeline-tracks context doc)))))
      (.setHeight timeline (max (.getHeight pane) (.getMinHeight pane))))
    (when-not (= (:mode @(:state context)) (.getValue ^ComboBox (:mode-choice context)))
      (swap! (:state context) assoc :refreshing true)
      (.setValue ^ComboBox (:mode-choice context) (:mode @(:state context)))
      (swap! (:state context) assoc :refreshing false))
    (when-let [^Button mode-btn (:mode-button context)]
      (let [animate? (= "animate" (:mode @(:state context)))
            expected (tr context (if animate? "mode-animate" "mode-setup"))
            classes (.getStyleClass mode-btn)]
        (when (not= expected (.getText mode-btn))
          (.setText mode-btn expected))
        (if animate?
          (when-not (.contains classes "mode-animate") (.add classes "mode-animate"))
          (.remove classes "mode-animate"))))
    (when-let [^ToggleButton ghost-btn (:ghost-top-button context)]
      (let [on? (boolean (:ghosting @(:state context)))]
        (when (not= on? (.isSelected ghost-btn))
          (.setSelected ghost-btn on?))))
    (when (not= (:tool @(:state context)) (.getValue ^ComboBox (:tool-choice context)))
      (swap! (:state context) assoc :refreshing true)
      (.setValue ^ComboBox (:tool-choice context) (:tool @(:state context)))
      (swap! (:state context) assoc :refreshing false))
    (when (and (:palette-fields context) (nil? (:drag state)))
      (let [bone (selected-bone context doc)
            frame (mesh-manipulator context doc)
            sampled (if frame (mesh-palette-values context doc frame) (displayed-bone context doc bone))]
        (doseq [[property ^TextField field] (:palette-fields context)]
          (.setDisable field (or (nil? bone) (and (= "animate" (:mode state)) (boolean (or (:mixer-enabled state) (:mix-enabled state) (:mix-transition state))))))
          (let [text (when frame (if (#{"x" "y"} property)
                                   "网格选中顶点的中心位置（当前坐标空间）"
                                   "对选中顶点应用增量变形；旋转/倾斜为角度，缩放为倍率，应用后归零/一。"))]
            (when (not= text (some-> (.getTooltip field) .getText))
              (.setTooltip field (when text (Tooltip. text)))))
          (when-not (= field (some-> field .getScene .getFocusOwner))
            (let [value (double (get sampled (keyword property) 0.0))
                  text (format "%.2f" value)]
              (when (not= text (.getText field))
                (.setText field text)
                (reset! (ui/user-data field ::last-number-text) text)))))))
    (when (:group-keys context)
      (let [baseline (baseline-document context)
            state @(:state context)
            bone (selected-bone context doc)
            current (entity (data/sample-pose doc (:id animation) (:time state)) (:id bone))
            saved (entity (data/sample-pose baseline (:id animation) (:time state)) (:id bone))
            tracks (:tracks (entity (:animations baseline) (:id animation)))]
        (doseq [[^Button control properties] (:group-keys context)]
          (.setDisable control (nil? bone))
          (let [edited (and (:pending-pose state) (coll/any? #(not= (get current (keyword %)) (get saved (keyword %))) properties))
                keyed (coll/any? (fn [track] (and (= (:id bone) (:bone track)) (contains? (set properties) (:property track))
                                                  (coll/any? #(== (:time state) (:time %)) (:keys track)))) tracks)]
            (.setStyle control (str "-fx-text-fill: " (cond edited "#eda151" keyed "#e67770" :else "#84c779") ";"))))))
    (when (:palette-fields context)
      (let [focus (some-> ^Node (:root context) .getScene .getFocusOwner)]
        (swap! (:state context) assoc :editing-local-scale
               (contains? (set (mapv (:palette-fields context) ["scale-x" "scale-y"])) focus))))
    (doseq [^ToggleButton control (:space-buttons context)]
      (.setSelected control (= (.getId control) (str "skeletal-space-" (:coordinate-space @(:state context)))))
      (.setStyle control (if (and (= "skeletal-space-local" (.getId control)) (:editing-local-scale @(:state context))
                                  (= "world" (:coordinate-space @(:state context)))) "-fx-text-fill: #eda151;" "")))
    (when-let [control (:mix-enabled-control context)]
      (.setSelected ^CheckBox control (boolean (:mix-enabled @(:state context)))))
    (when-let [control (:auto-key-button context)]
      (.setSelected ^ToggleButton control (boolean (:auto-key @(:state context)))))
    (when-let [control (:key-edited-button context)]
      (let [pending (tools/pending-document @(:state context) (baseline-document context))]
        (.setDisable ^Button control (nil? pending))
        (.setStyle ^Button control (if pending "-fx-text-fill: #eda151;" ""))))
    (doseq [^ToggleButton control (:tool-buttons context)]
      (.setSelected control (= (.getId control) (str "skeletal-tool-" (:tool @(:state context)))))
      (.setDisable control (and (= "skeletal-tool-create" (.getId control)) (not= "setup" (:mode @(:state context))))))
    (let [state @(:state context)
          tracks (timeline-tracks context doc)
          properties (mapv navigation/channel-id tracks)
          property (or (first (:selected-key state)) (when (coll/any? #{(:property state)} properties) (:property state)) (first properties))
          track (coll/first-where #(= property (navigation/channel-id %)) tracks)
          key (coll/first-where #(= (second (:selected-key state)) (:time %)) (:keys track))
          interpolation (get key :interpolation (:interpolation state))]
      (swap! (:state context) assoc :refreshing true :property property)
      (when (not= properties (vec (.getItems ^ComboBox (:property-choice context))))
        (.setAll (.getItems ^ComboBox (:property-choice context)) ^java.util.Collection properties))
      (when (not= property (.getValue ^ComboBox (:property-choice context)))
        (.setValue ^ComboBox (:property-choice context) property))
      (when (not= interpolation (.getValue ^ComboBox (:interpolation-choice context)))
        (.setValue ^ComboBox (:interpolation-choice context) interpolation))
      (swap! (:state context) assoc :refreshing false))
    (when-let [refresh-curve (or (ui/user-data (:root context) ::refresh-curve) (:refresh-curve context))] (refresh-curve))
    (when-let [refresh-toolbar (ui/user-data (:root context) ::refresh-animation-toolbar)] (refresh-toolbar))
    (when-let [field ^TextField (:current-frame context)]
      (when-not (.isFocused field)
        (let [frame (* (:fps @(:state context)) (:time @(:state context)))
              text (format "%.1f" (double frame))]
          (when (not= text (.getText field)) (.setText field text)))))
    (when-let [field (.lookup ^Node (:inspector context) "#skeletal-inspector-frame")]
      (when-not (.isFocused field)
        (.setText ^TextField field (str (long (Math/round (* (:fps @(:state context) 30.0) (:time @(:state context)))))))))
    (.setText ^Label (:time-label context) (format "%.3f s" (double (:time @(:state context)))))
    (.setText ^Button (:play-button context) (tr context (if (:playing @(:state context)) "pause" "play")))
    (let [state @(:state context)
          token [doc (select-keys state [:selected-kind :selected :selected-bones :selected-slots :vertex :vertices :mesh-edge :mesh-pivot :selection-box :bone-selection-box :slot-selection-box :pointer :brush-mode :brush-radius :weight-bone :weight-bones :weight-pies :weight-overlay :weight-selected-only :binding :tool :coordinate-space :mode :time :zoom :pan-x :pan-y :show-bones :show-images :show-names :hidden-bones :hidden-slots :animation :reference-image :reference-opacity :ghosting :ghost-before :ghost-after :ghost-step :ghost-opacity :ghost-while-playing :ghost-selected-only :show-workspace-peers :peer-animations :sync-peer-animations :peer-animation-override :pinned-skins :lattice-enabled :lattice :playing :mixer-enabled :mixer-state :mix-state :mix-enabled :mix-overlay :mix-alpha :mix-transition :preview-time])
                 (.getWidth ^Canvas (:canvas context)) (.getHeight ^Canvas (:canvas context))]
          timeline-token [doc (select-keys state [:selected-kind :selected :selected-bones :selected-slots :animation :time :timeline-pan :timeline-zoom :selected-key :selected-keys :key-selection-box :physics-scope])
                          (.getWidth ^Canvas (:timeline context)) (.getHeight ^Canvas (:timeline context))]
          tree-visual-token [(:active-skin doc) (:animation state) (:hidden-bones state) (:hidden-slots state) (:mode state)
                             (mapv #(get-in % [:attachment :name]) (:slots (sampled-slots context doc)))]]
      (when (not= tree-visual-token (:tree-visual-token state))
        (.refresh ^TreeView (:tree context))
        (swap! (:state context) assoc :tree-visual-token tree-visual-token))
      (when (not= token (:draw-token state))
        (draw! context)
        (swap! (:state context) assoc :draw-token token))
      (when (not= timeline-token (:timeline-token state))
        (draw-timeline! context)
        (swap! (:state context) assoc :timeline-token timeline-token)))
    (swap! (:state context) assoc :last-document doc :last-animation (:id animation) :inspector-sample-time (:time @(:state context)))))

(defn- refresh! [context elapsed]
  (when (synchronize-resource! context)
    (refresh-resource! context elapsed)))

(g/defnode SkeletalAnimationView
  (inherits view/WorkbenchView)
  (output sidebar-panes g/Any (g/constantly [])))

(defn- graph-toolbar-actions [context]
  (let [state (:state context)
        capture (fn capture-scope []
                  (let [unlocked (assoc context :state (atom (assoc @state :graph-lock false)))
                        ids (coll/into-> (timeline-tracks unlocked (document context)) #{} (map navigation/channel-id))]
                    (swap! state assoc :graph-locked-channels ids
                           :graph-locked-selection (select-keys @state [:selected-kind :selected :selected-bones :selected-slots :selected-attachment :tree-selection]))))
        store (fn store-curves []
                (let [id (:animation @state)]
                  (if (get-in @state [:graph-stored id])
                    (swap! state update :graph-stored dissoc id)
                    (swap! state assoc-in [:graph-stored id]
                           {:animation (animation context (document context))
                            :channels (:channels (curve-state context))}))))]
    {:lock capture
     :refresh capture
     :filter (fn focus-curve-filter []
               (when-let [field (.lookup ^Node (:root context) "#skeletal-curve-filter")]
                 (.requestFocus ^Node field)))
     :select (fn select-visible-bones []
               (let [ids (coll/into-> (timeline-tracks context (document context)) #{} (keep :bone))]
                 (when (pos? (count ids))
                   (swap! state assoc :selected-attachment nil :tree-selection nil :selected-kind :bone :selected (first (sort ids))
                          :selected-bones ids :selected-slots #{}))))
     :store store
     :swap (fn swap-stored-curves []
             (let [id (:animation @state)
                   stored (get-in @state [:graph-stored id])
                   current {:animation (animation context (document context)) :channels (:channels (curve-state context))}]
               (when stored
                 (change! context (fn restore-curves [doc]
                                    (update doc :animations (fn [clips] (mapv #(if (= id (:id %)) (:animation stored) %) clips)))))
                 (swap! state assoc-in [:graph-stored id] current))))
     :bias (fn bias-selected-keys [amount]
             (let [graph (curve-state context)
                   changes (coll/into-> (:channels graph) []
                             (remove :discrete)
                             (mapcat (fn [{:keys [property keys]}]
                                       (coll/into-> keys []
                                         (keep (fn [key]
                                                 (when (contains? (:selected-refs graph) [property (:time key)])
                                                   (let [neighbor (if (neg? amount)
                                                                    (peek (filterv #(< (:time %) (:time key)) keys))
                                                                    (coll/first-where #(> (:time %) (:time key)) keys))]
                                                     (when neighbor
                                                       {:key (assoc key :track property) :time (:time key)
                                                        :value (+ (:value key) (* (abs amount) (- (:value neighbor) (:value key))))})))))))))]
               (when (pos? (count changes)) (move-curve-keys! context changes))))}))

(defn- install-animation-toolbar! [context playback curve-strip]
  (let [state (:state context)
        result (animation-toolbar/install!
                 {:root (:root context) :state state :tr #(tr context %) :playback playback :curve-strip curve-strip
                  :animation-choice (:animation-choice context) :current-frame (:current-frame context) :time-label (:time-label context)
                  :read-ruler! (fn read-animation-ruler []
                                 (assoc (curve-state context) :view-range ((:view-range (:curve context)))))
                  :graph-visible? (fn graph-visible? []
                                    (= 1 (.getSelectedIndex (.getSelectionModel ^TabPane (first (.getChildren ^VBox (:animation-dock context)))))))
                  :actions (merge (graph-toolbar-actions context) {:cut (fn cut-keys []
                                                                          (when (pos? (count (selected-key-refs context (document context))))
                                                                            (copy-keys! context) (delete-key! context)))
                                                                   :key (fn key-current [] (attempt! context #(key-properties! context (mapv :property (timeline-tracks context (document context))))))
                                                                   :edited (fn key-changed [] (attempt! context #(key-edited! context)))
                                                                   :end (fn last-frame []
                                                                          (let [duration (or (:duration (animation context (document context))) 0.0)]
                                                                            (swap! state assoc :playing false :time duration :preview-time duration)))})})]
    (doseq [[id command] [["skeletal-play" :play] ["skeletal-rewind" :start]
                          ["skeletal-previous-frame" :previous-frame] ["skeletal-next-frame" :next-frame]
                          ["skeletal-previous-key" :previous-key] ["skeletal-next-key" :next-key]
                          ["skeletal-toolbar-end" :end]]]
      (let [control ^Button (.lookup ^Node (:rows result) (str "#" id))]
        ;; Newly built toolbar skins are not attached yet; locate in its rows.
        (when control (.setOnAction control (ui/event-handler _ (transport! context command))))))
    (ui/user-data! (:root context) ::refresh-animation-toolbar (:refresh! result))
    result))

(defn export-game-resources!
  "Export runtime assets, preserving undo for additions/stateless changes.
  Unrelated disk changes require an explicit normal project reload."
  [context target-dir]
  (when-let [result (attempt!
                      context
                      (fn export-runtime-assets []
                        (let [state @(:state context)
                              doc (baseline-document context)
                              lint-summary (linter/summarize (linter/lint-document doc (:project-root context)))
                              options {:format (keyword (or (:export-format state) "json"))
                                       :emit-two-color-material (boolean (:export-two-color-material state))
                                       :emit-runtime-helper (boolean (:export-runtime-helper state))
                                       :emit-native-extension (boolean (:export-native-extension state))
                                       :create-go-bones (not (false? (:export-create-go-bones state)))}
                              result (animation-io/export-project-with-options!
                                       doc (:project-root context) target-dir options)
                              paths (coll/into-> (into (:files result) (:texture-files result)) #{}
                                      (map #(resource/file->proj-path (:project-root context) %)))]
                          ((requiring-resolve 'editor.craft-project/safe-refresh!) (:project context) paths)
                          (cond-> result
                            (pos? (:errors lint-summary))
                            (update :warnings conj (str "Rig Health Check detected " (:errors lint-summary) " error(s); open Rig Health Check… to inspect."))))))]
    (message! context (str (tr context "exported") " " (:spinescene result)
                           (when (pos? (count (:warnings result)))
                             (str " · " (coll/join-to-string " · " (:warnings result))))))))

(defn- export-workspace-batch-ui!
  [context target-dir]
  (when-let [result (attempt!
                      context
                      (fn export-batch []
                        (let [state @(:state context)
                              options {:format (keyword (or (:export-format state) "json"))
                                       :emit-two-color-material (boolean (:export-two-color-material state))
                                       :emit-runtime-helper (boolean (:export-runtime-helper state))
                                       :emit-native-extension (boolean (:export-native-extension state))
                                       :create-go-bones (not (false? (:export-create-go-bones state)))}
                              result (animation-io/export-workspace-batch!
                                       (baseline-document context) (:project-root context) target-dir options)
                              paths (coll/into-> (:files result) #{}
                                      (map #(resource/file->proj-path (:project-root context) %)))]
                          ((requiring-resolve 'editor.craft-project/safe-refresh!) (:project context) paths)
                          result)))]
    (message! context (str (tr context "exported") " " (:count result) " skeleton(s)"
                           (when (pos? (count (:warnings result)))
                             (str " · " (coll/join-to-string " · " (:warnings result))))))))

(defn- open-live-preview-window!
  "Open an independent non-modal floating preview Stage that continuously plays
  the current skeleton (including multi-track mixer and Physics 4.2) while the
  main viewport remains free for Setup / vertex / weight editing."
  [context]
  (let [stage (Stage.)
        preview-canvas (Canvas. 420.0 360.0)
        playing (atom true)
        speed (atom 1.0)
        zoom-factor (atom 0.75)
        bg-mode (atom "Checkerboard")
        init-doc (try (document context) (catch Exception _ nil))
        init-anims (mapv :id (:animations init-doc))
        init-skins (let [s (vec (data/skin-names init-doc))] (if (seq s) s ["default"]))
        selected-anim (atom (or (:animation @(:state context)) (first init-anims)))
        selected-skin (atom (or (:active-skin init-doc) (first init-skins) "default"))
        show-overlay (atom false)
        sim-time (atom 0.0)
        last-ns (atom 0)
        pose-cache (atom nil)
        play-btn (Button. (tr context "pause"))
        ^ComboBox anim-combo (doto (ComboBox. (FXCollections/observableArrayList ^java.util.Collection init-anims))
                               (.setPrefWidth 100.0))
        ^ComboBox skin-combo (doto (ComboBox. (FXCollections/observableArrayList ^java.util.Collection init-skins))
                               (.setPrefWidth 95.0))
        ^ComboBox bg-combo (doto (ComboBox. (FXCollections/observableArrayList ^java.util.Collection ["Checkerboard" "Dark" "Light" "Green"]))
                             (.setPrefWidth 100.0))
        ^CheckBox overlay-box (CheckBox. (tr context "preview-overlay"))
        speed-slider (doto (Slider. 0.1 2.0 1.0) (.setPrefWidth 70.0))
        zoom-slider (doto (Slider. 0.2 2.5 0.75) (.setPrefWidth 70.0))
        _ (when @selected-anim (.setValue anim-combo @selected-anim))
        _ (when @selected-skin (.setValue skin-combo @selected-skin))
        _ (.setValue bg-combo "Checkerboard")
        bar (doto (HBox. 6.0 (into-array Node [play-btn anim-combo skin-combo bg-combo overlay-box
                                               (label "x") speed-slider
                                               (label (tr context "preview-zoom")) zoom-slider]))
              (.setAlignment Pos/CENTER_LEFT)
              (.setPadding (Insets. 6.0)))
        canvas-host (doto (StackPane. (into-array Node [preview-canvas])) (.setMinSize 160.0 160.0))
        root (doto (BorderPane.) (.setTop bar) (.setCenter canvas-host))
        draw-bg! (fn [^GraphicsContext gc ^double w ^double h mode]
                   (case mode
                     "Dark" (do (.setFill gc (Color/web "#222426")) (.fillRect gc 0.0 0.0 w h))
                     "Light" (do (.setFill gc (Color/web "#e4e7ea")) (.fillRect gc 0.0 0.0 w h))
                     "Green" (do (.setFill gc (Color/web "#00b140")) (.fillRect gc 0.0 0.0 w h))
                     (let [tile 16.0
                           cols (int (Math/ceil (/ w tile)))
                           rows (int (Math/ceil (/ h tile)))]
                       (dotimes [r rows]
                         (dotimes [c cols]
                           (.setFill gc (Color/web (if (even? (+ r c)) "#35373a" "#2b2d30")))
                           (.fillRect gc (* c tile) (* r tile) tile tile))))))
        timer (proxy [AnimationTimer] []
                (handle [^long now]
                  (let [prev @last-ns
                        dt (if (and (pos? prev) @playing)
                             (min 0.1 (* @speed (/ (double (- now prev)) 1.0e9)))
                             0.0)
                        _ (reset! last-ns now)
                        raw-doc (try (document context) (catch Exception _ nil))
                        doc (if (and raw-doc @selected-skin (not= @selected-skin (:active-skin raw-doc)))
                              (try (data/select-skin raw-doc @selected-skin) (catch Exception _ raw-doc))
                              raw-doc)
                        st @(:state context)
                        w (max 1.0 (.getWidth preview-canvas))
                        h (max 1.0 (.getHeight preview-canvas))
                        gc (.getGraphicsContext2D preview-canvas)]
                    (draw-bg! gc w h @bg-mode)
                    (when doc
                      (let [clip (or (coll/first-where #(= @selected-anim (:id %)) (:animations doc))
                                     (animation context doc)
                                     (first (:animations doc)))
                            anim-id (:id clip)
                            dur (double (or (:duration clip) 1.0))
                            t (if (pos? dur) (mod (+ @sim-time dt) dur) 0.0)
                            _ (reset! sim-time t)
                            zoom (* (double @zoom-factor) (double (:zoom st 1.0)))
                            pan-x (* 0.5 w)
                            pan-y (* 0.65 h)
                            preview-ctx (assoc context
                                          :state (atom (assoc st :mode "animate" :time t :zoom zoom
                                                              :pan-x pan-x :pan-y pan-y)))
                            sampled (if (:mixer-enabled st)
                                      (or (:mixer-sample st) (slots/sample-slots doc anim-id t))
                                      (slots/sample-slots doc anim-id t))
                            pose (if (:mixer-enabled st)
                                   (or (get-in st [:mixer-sample :pose])
                                       (data/evaluate-pose-with-slots doc anim-id t slots/sample-slots))
                                   (let [res (data/evaluate-pose-with-slots-state doc anim-id t @pose-cache slots/sample-slots)]
                                     (reset! pose-cache (:state res))
                                     (:pose res)))
                            img (render/render-image (int w) (int h) (render-slots preview-ctx doc sampled pose))]
                        (when img
                          (.drawImage gc (SwingFXUtils/toFXImage img nil) 0.0 0.0))
                        (when @show-overlay
                          (let [transforms (or (:transforms pose) (constraints/world-transforms (:bones pose)))
                                pose-bones (or (:bones pose) (:bones doc))
                                to-sx (fn [^double wx] (+ pan-x (* wx zoom)))
                                to-sy (fn [^double wy] (- pan-y (* wy zoom)))]
                            (.setStroke gc (Color/web "#78e8ed"))
                            (.setLineWidth gc 1.5)
                            (doseq [b pose-bones
                                    :let [m (get transforms (:id b))
                                          [x0 y0] (geometry/transform-point m [0.0 0.0])
                                          [x1 y1] (geometry/transform-point m [(double (:length b 0.0)) 0.0])]]
                              (.strokeLine gc (to-sx x0) (to-sy y0) (to-sx x1) (to-sy y1))
                              (.fillOval gc (- (to-sx x0) 2.5) (- (to-sy y0) 2.5) 5.0 5.0))
                            (.setStroke gc (Color/web "#60f000"))
                            (doseq [sl (:slots sampled)
                                    :let [att (:attachment sl)]
                                    :when (and (= "boundingbox" (:type att)) (seq (:vertices att)))]
                              (let [m (get transforms (:bone sl))
                                    pts (mapv (fn [[vx vy]]
                                                (let [[wx wy] (geometry/transform-point m [(double vx) (double vy)])]
                                                  [(to-sx wx) (to-sy wy)]))
                                              (:vertices att))
                                    xs (double-array (mapv first pts))
                                    ys (double-array (mapv second pts))]
                                (.strokePolygon gc xs ys (count pts)))))))))))]
    (.bind (.widthProperty preview-canvas) (.widthProperty canvas-host))
    (.bind (.heightProperty preview-canvas) (.heightProperty canvas-host))
    (.setOnAction play-btn
                  (ui/event-handler _
                    (let [next-playing (swap! playing not)]
                      (.setText play-btn (tr context (if next-playing "pause" "play"))))))
    (.setOnAction anim-combo
                  (ui/event-handler _
                    (when-let [v (.getValue anim-combo)]
                      (reset! selected-anim (str v))
                      (reset! sim-time 0.0)
                      (reset! pose-cache nil))))
    (.setOnAction skin-combo
                  (ui/event-handler _
                    (when-let [v (.getValue skin-combo)]
                      (reset! selected-skin (str v))
                      (reset! pose-cache nil))))
    (.setOnAction bg-combo
                  (ui/event-handler _
                    (when-let [v (.getValue bg-combo)]
                      (reset! bg-mode (str v)))))
    (.setOnAction overlay-box
                  (ui/event-handler _
                    (reset! show-overlay (.isSelected overlay-box))))
    (.addListener (.valueProperty speed-slider)
                  (reify ChangeListener (changed [_ _ _ v] (reset! speed (double v)))))
    (.addListener (.valueProperty zoom-slider)
                  (reify ChangeListener (changed [_ _ _ v] (reset! zoom-factor (double v)))))
    (.setTitle stage (tr context "live-preview-window"))
    (when-let [owner (some-> ^Node (:root context) .getScene .getWindow)]
      (.initOwner stage owner))
    (.setScene stage (Scene. root 680.0 440.0))
    (.setOnHidden stage (ui/event-handler _ (.stop timer)))
    (.start timer)
    (.show stage)
    stage))

(defn- open-rig-health-dialog! [context]
  (let [issues-atom (atom (linter/lint-document (document context) (:project-root context)))
        dialog (Dialog.)
        ^Label summary-lbl (label "")
        ^ListView list-view (doto (ListView.) (.setPrefSize 540.0 260.0))
        refresh-issues! (fn []
                          (let [issues (linter/lint-document (document context) (:project-root context))
                                {:keys [errors warnings infos]} (linter/summarize issues)
                                ^java.util.Collection labels (mapv (fn [{:keys [severity message]}]
                                                                     (str "[" (string/upper-case (name severity)) "] " message))
                                                                   issues)]
                            (reset! issues-atom issues)
                            (.setText summary-lbl
                                      (if (zero? (count issues))
                                        (tr context "rig-health-clean")
                                        (str "Errors: " errors " · Warnings: " warnings " · Info: " infos)))
                            (.setAll (.getItems list-view) labels)))
        quick-fix-btn (doto (Button. (tr context "rig-health-quick-fix"))
                        (.setOnAction (ui/event-handler _
                                        (attempt! context
                                                  (fn apply-quick-fix []
                                                    (let [res (linter/quick-fix-document (document context))]
                                                      (when (seq (:fixes res))
                                                        (change! context (fn [_] (:document res)))
                                                        (message! context (coll/join-to-string " · " (mapv :message (:fixes res)))))
                                                      (refresh-issues!)))))))]
    (refresh-issues!)
    (.addListener (.selectedIndexProperty (.getSelectionModel list-view))
                  (reify ChangeListener
                    (changed [_ _ _ idx]
                      (let [i (int idx)
                            issues @issues-atom]
                        (when (and (>= i 0) (< i (count issues)))
                          (let [{:keys [kind id]} (nth issues i)]
                            (when (and kind id (contains? #{:bone :slot :event} kind))
                              (set-selection! context kind id))))))))
    (.setTitle dialog (tr context "rig-health-check"))
    (.setContent (.getDialogPane dialog) (column [(row [summary-lbl quick-fix-btn]) list-view]))
    (.addAll (.getButtonTypes (.getDialogPane dialog)) ^java.util.Collection [ButtonType/CLOSE])
    (.showAndWait dialog)))

(defn- open-nested-attachments-dialog! [context]
  (let [doc (document context)
        bone-ids (mapv :id (:bones doc))
        initial (mapv (fn [entry]
                        {:id (or (:id entry) (:child-armature entry) "child_armature")
                         :bone (or (:bone entry) (first bone-ids) "root")
                         :spinemodel (or (:spinemodel entry) (str "/" (or (:child-armature entry) "child") ".spinemodel"))})
                      (:nested-armatures doc))
        entries (atom initial)
        dialog (Dialog.)
        ^ListView list-view (doto (ListView.) (.setPrefSize 480.0 160.0))
        refresh-list! (fn []
                        (let [^java.util.Collection items (mapv (fn [{:keys [id bone spinemodel]}]
                                                                  (str bone "  →  " id " (" spinemodel ")"))
                                                                @entries)]
                          (.setAll (.getItems list-view) items)))
        ^ComboBox bone-combo (doto (ComboBox. (FXCollections/observableArrayList ^java.util.Collection bone-ids))
                               (.setPrefWidth 130.0))
        _ (when (seq bone-ids) (.setValue bone-combo (first bone-ids)))
        id-field (doto (TextField. "child_weapon") (.setPrefWidth 110.0))
        model-field (doto (TextField. "/weapon/weapon.spinemodel") (.setPrefWidth 190.0))
        parent-model-field (doto (TextField. (str "/" (:name doc) "/" (:name doc) ".spinemodel")) (.setPrefWidth 240.0))
        out-dir-field (doto (TextField. (str (:name doc) "_nested")) (.setPrefWidth 160.0))
        add-btn (doto (Button. "+")
                  (.setOnAction (ui/event-handler _
                                  (let [b (str (or (.getValue bone-combo) "root"))
                                        cid (string/trim (.getText id-field))
                                        m (string/trim (.getText model-field))]
                                    (when (and (not (string/blank? cid)) (not (string/blank? m)))
                                      (swap! entries conj {:id cid :bone b :spinemodel m})
                                      (refresh-list!))))))
        del-btn (doto (Button. "-")
                  (.setOnAction (ui/event-handler _
                                  (let [idx (.getSelectedIndex (.getSelectionModel list-view))]
                                    (when (and (>= idx 0) (< idx (count @entries)))
                                      (swap! entries (fn [v] (into (subvec v 0 idx) (subvec v (inc idx)))))
                                      (refresh-list!))))))
        export-btn (doto (Button. (tr context "nested-export-collection"))
                     (.setOnAction (ui/event-handler _
                                     (attempt! context
                                               (fn export-nested []
                                                 (let [res (animation-io/export-nested-collection!
                                                             (:project-root context)
                                                             (.getText out-dir-field)
                                                             (:name doc)
                                                             (.getText parent-model-field)
                                                             @entries)]
                                                   (change! context #(assoc % :nested-armatures @entries))
                                                   (workspace/resource-sync! (:workspace context))
                                                   (message! context (str (tr context "exported") " " (:collection res)))))))))
        _ (refresh-list!)
        content (column [(doto (label (tr context "nested-help")) (.setWrapText true))
                         (row [(label "Parent") parent-model-field (label "Dir") out-dir-field])
                         (row [bone-combo id-field model-field add-btn del-btn])
                         list-view
                         export-btn])]
    (.setTitle dialog (tr context "nested-attachments"))
    (.setContent (.getDialogPane dialog) content)
    (.addAll (.getButtonTypes (.getDialogPane dialog)) ^java.util.Collection [ButtonType/CLOSE])
    (.showAndWait dialog)))

(defn- open-retarget-dialog! [context]
  (let [ws-docs (project/documents (baseline-document context))
        skel-names (mapv :name ws-docs)
        by-name (into {} (map (juxt :name :document)) ws-docs)
        ^Dialog dialog (Dialog.)
        ^ComboBox src-skel-combo (doto (ComboBox. (FXCollections/observableArrayList ^java.util.Collection skel-names))
                                   (.setPrefWidth 200.0))
        ^ComboBox src-anim-combo (doto (ComboBox.) (.setPrefWidth 200.0))
        ^TextField target-anim-field (doto (TextField. "") (.setPrefWidth 200.0))
        ^TextField strip-field (doto (TextField. "") (.setPrefWidth 120.0))
        ^TextField add-field (doto (TextField. "") (.setPrefWidth 120.0))
        refresh-anims! (fn [skel-name]
                         (let [src-doc (get by-name skel-name)
                               anim-ids (mapv :id (:animations src-doc))
                               ^java.util.Collection items anim-ids]
                           (.setAll (.getItems src-anim-combo) items)
                           (when (seq anim-ids)
                             (.setValue src-anim-combo (first anim-ids))
                             (.setText target-anim-field (str (first anim-ids) "_retargeted")))))]
    (when (seq skel-names)
      (.setValue src-skel-combo (first skel-names))
      (refresh-anims! (first skel-names)))
    (.setOnAction src-skel-combo
                  (ui/event-handler _
                    (when-let [v (.getValue src-skel-combo)]
                      (refresh-anims! (str v)))))
    (.setOnAction src-anim-combo
                  (ui/event-handler _
                    (when-let [v (.getValue src-anim-combo)]
                      (.setText target-anim-field (str v "_retargeted")))))
    (.setTitle dialog (tr context "retarget-animation"))
    (.setContent (.getDialogPane dialog)
                 (column [(row [(label (tr context "retarget-source-skeleton")) src-skel-combo])
                          (row [(label (tr context "retarget-source-animation")) src-anim-combo])
                          (row [(label (tr context "retarget-target-animation")) target-anim-field])
                          (row [(label (tr context "retarget-strip-prefix")) strip-field
                                (label (tr context "retarget-add-prefix")) add-field])]))
    (.addAll (.getButtonTypes (.getDialogPane dialog)) ^java.util.Collection [ButtonType/OK ButtonType/CANCEL])
    (when (= ButtonType/OK (.orElse (.showAndWait dialog) nil))
      (attempt! context
                (fn apply-retarget []
                  (let [src-doc (get by-name (str (.getValue src-skel-combo)))
                        src-anim (some-> (.getValue src-anim-combo) str)
                        dst-anim (string/trim (.getText target-anim-field))
                        res (tools-extra/retarget-animation
                              src-doc src-anim (document context) dst-anim
                              {:strip-prefix (string/trim (.getText strip-field))
                               :add-prefix (string/trim (.getText add-field))
                               :overwrite true})]
                    (change! context (fn [_] (:document res)))
                    (swap! (:state context) assoc :animation dst-anim :time 0.0)
                    (message! context (str (tr context "retarget-animation") " " dst-anim
                                           " · mapped: " (count (:mapped-bones res))
                                           (when (seq (:skipped-bones res))
                                             (str " · skipped: " (count (:skipped-bones res))))))))))))

(defn- open-pose-library-dialog! [context]
  (let [^Dialog dialog (Dialog.)
        ^TextField name-field (doto (TextField. "pose_1") (.setPrefWidth 180.0))
        ^ListView list-view (doto (ListView.) (.setPrefSize 360.0 180.0))
        ^Slider blend-slider (doto (Slider. 0.0 1.0 1.0) (.setPrefWidth 180.0))
        ^Label blend-lbl (label "100%")
        refresh-poses! (fn []
                         (let [names (vec (sort (keys (:pose-library (document context)))))
                               ^java.util.Collection items names]
                           (.setAll (.getItems list-view) items)))
        ^Button capture-btn
        (doto (Button. (tr context "pose-capture"))
          (.setOnAction (ui/event-handler _
                          (attempt! context
                                    (fn do-capture []
                                      (let [st @(:state context)
                                            pname (string/trim (.getText name-field))
                                            doc (document context)
                                            anim-id (when (= "animate" (:mode st)) (:animation st))
                                            snapshot (tools-extra/capture-pose doc anim-id (:time st 0.0))]
                                        (change! context #(tools-extra/save-pose % pname snapshot))
                                        (refresh-poses!)
                                        (message! context (str (tr context "pose-capture") ": " pname))))))))
        ^Button apply-btn
        (doto (Button. (tr context "pose-apply"))
          (.setOnAction (ui/event-handler _
                          (when-let [sel (.getSelectedItem (.getSelectionModel list-view))]
                            (attempt! context
                                      (fn do-apply []
                                        (let [st @(:state context)
                                              res (tools-extra/apply-pose
                                                    (document context) (str sel)
                                                    {:mode (:mode st "setup")
                                                     :animation-id (:animation st)
                                                     :time (:time st 0.0)
                                                     :blend (.getValue blend-slider)})]
                                          (change! context (fn [_] (:document res)))
                                          (message! context (str (tr context "pose-apply") ": " sel
                                                                 " (" (:bones-applied res) " bones)")))))))))
        ^Button delete-btn
        (doto (Button. (tr context "delete-key"))
          (.setOnAction (ui/event-handler _
                          (when-let [sel (.getSelectedItem (.getSelectionModel list-view))]
                            (attempt! context
                                      (fn do-delete []
                                        (change! context #(tools-extra/delete-pose % (str sel)))
                                        (refresh-poses!)))))))]
    (.addListener (.valueProperty blend-slider)
                  (reify ChangeListener
                    (changed [_ _ _ v]
                      (.setText blend-lbl (str (Math/round (* 100.0 (double v))) "%")))))
    (refresh-poses!)
    (.setTitle dialog (tr context "pose-library"))
    (.setContent (.getDialogPane dialog)
                 (column [(row [name-field capture-btn])
                          list-view
                          (row [(label (tr context "pose-blend")) blend-slider blend-lbl])
                          (row [apply-btn delete-btn])]))
    (.addAll (.getButtonTypes (.getDialogPane dialog)) ^java.util.Collection [ButtonType/CLOSE])
    (.showAndWait dialog)))

(defn- set-mode! [context mode]
  (when (contains? #{"setup" "animate"} mode)
    (when (= "animate" mode)
      (change! context ensure-animation))
    (swap! (:state context)
           (fn change-mode [s]
             (cond-> (assoc s :mode mode :playing false :inspector-token nil)
               (= "animate" mode) (assoc :mesh-mode "modify")
               (and (= "animate" mode) (= "create" (:tool s))) (assoc :tool "move"))))))

(defn- toggle-mode! [context]
  (set-mode! context (if (= "animate" (:mode @(:state context))) "setup" "animate")))

(defn- toggle-selected-visibility! [context]
  (let [{:keys [selected-kind selected]} @(:state context)]
    (case selected-kind
      :bone (when selected (toggle-bone-visibility! context selected))
      :slot (when selected (toggle-slot-visibility! context selected))
      nil)))

(defn- open-rename-dialog!
  ([context]
   (let [st @(:state context)]
     (open-rename-dialog! context (:selected-kind st) (:selected st))))
  ([context kind id]
   (let [doc (document context)
         [target-kind current-id]
         (cond
           (and (= :animation kind) id) [:animation id]
           (and (= :bone kind) id) [:bone id]
           (and (= :slot kind) id) [:slot id]
           (and (= "animate" (:mode @(:state context))) (:animation @(:state context))) [:animation (:animation @(:state context))]
           :else nil)]
     (when (and target-kind current-id)
       (let [^Dialog dialog (Dialog.)
             ^TextField field (doto (TextField. (str current-id)) (.setPrefWidth 260.0))]
         (.setTitle dialog (tr context "rename"))
         (.setContent (.getDialogPane dialog) (column [field]))
         (.addAll (.getButtonTypes (.getDialogPane dialog)) ^java.util.Collection [ButtonType/OK ButtonType/CANCEL])
         (ui/run-later (.requestFocus field) (.selectAll field))
         (when (= ButtonType/OK (.orElse (.showAndWait dialog) nil))
           (let [next-id (string/trim (.getText field))]
             (when (and (not (string/blank? next-id)) (not= next-id current-id))
               (case target-kind
                 :bone (rename-entity! context :bone current-id next-id data/update-bone)
                 :slot (rename-entity! context :slot current-id next-id data/update-slot)
                 :animation (attempt! context
                                      #(do (change! context (fn [d] (data/update-animation d current-id {:id next-id})))
                                           (when (= current-id (:animation @(:state context)))
                                             (swap! (:state context) assoc :animation next-id))))
                 nil)))))))))

(defn- text-input-target? [target]
  (loop [node target]
    (when (instance? Node node)
      (or (instance? javafx.scene.control.TextInputControl node)
          (instance? javafx.scene.control.ComboBoxBase node)
          (instance? javafx.scene.control.Spinner node)
          (recur (.getParent ^Node node))))))

(defn- install-global-shortcuts! [context]
  (let [^Node root (:root context)]
    (.addEventFilter root javafx.scene.input.KeyEvent/KEY_PRESSED
      (ui/event-handler event
        (let [^javafx.scene.input.KeyEvent ev event
              code (.getCode ev)
              target (.getTarget ev)
              shortcut (.isShortcutDown ev)
              ctrl (.isControlDown ev)
              alt (.isAltDown ev)
              shift (.isShiftDown ev)]
          (when-not (text-input-target? target)
            (cond
              (and (= KeyCode/TAB code) (or shortcut ctrl) (not alt))
              (do (toggle-mode! context) (.consume ev))

              (and (= KeyCode/TAB code) (not shortcut) (not ctrl) (not alt) (not shift))
              (let [st @(:state context)
                    prev (if (and (= "animate" (:mode st)) (= "create" (:previous-tool st)))
                           "move"
                           (or (:previous-tool st) "rotate"))]
                (select-tool! context prev)
                (.consume ev))

              (and (= KeyCode/G code) shortcut (not alt) (not shift))
              (do (swap! (:state context) update :ghosting #(not (boolean %)))
                  (.consume ev))

              (and (= KeyCode/L code) shortcut shift (not alt))
              (do (key-properties! context (mapv :property (timeline-tracks context (document context))))
                  (.consume ev))

              (and alt (not shortcut) (not ctrl) (not shift)
                   (contains? {KeyCode/DIGIT1 "local" KeyCode/DIGIT2 "parent" KeyCode/DIGIT3 "world"} code))
              (do (swap! (:state context) assoc :coordinate-space
                         (get {KeyCode/DIGIT1 "local" KeyCode/DIGIT2 "parent" KeyCode/DIGIT3 "world"} code))
                  (.consume ev))

              (and (= KeyCode/F2 code) (not shortcut) (not ctrl) (not alt))
              (do (open-rename-dialog! context) (.consume ev))

              (and (not shortcut) (not ctrl) (not alt) (not shift))
              (cond
                (= KeyCode/F code)
                (do (swap! (:state context) assoc :auto-fit true) (fit! context) (.consume ev))

                (= KeyCode/H code)
                (do (toggle-selected-visibility! context) (.consume ev))

                (= KeyCode/K code)
                (do (key-edited! context) (.consume ev))

                (contains? {KeyCode/C "rotate" KeyCode/V "move" KeyCode/X "scale" KeyCode/Z "shear" KeyCode/G "weights" KeyCode/B "pose" KeyCode/N "create"} code)
                (do (select-tool! context (get {KeyCode/C "rotate" KeyCode/V "move" KeyCode/X "scale" KeyCode/Z "shear" KeyCode/G "weights" KeyCode/B "pose" KeyCode/N "create"} code))
                    (.consume ev))

                :else nil)

              :else nil)))))))

(defn- open-find-replace-dialog! [context]
  (let [dialog (Dialog.)
        find-field (TextField.)
        replace-field (TextField.)
        regex-box (CheckBox. (tr context "use-regex"))
        content (column [(label (tr context "find-pattern")) find-field
                         (label (tr context "replace-with")) replace-field
                         regex-box])]
    (.setTitle dialog (tr context "find-replace"))
    (.setContent (.getDialogPane dialog) content)
    (.addAll (.getButtonTypes (.getDialogPane dialog)) ^java.util.Collection [ButtonType/OK ButtonType/CANCEL])
    (when (= ButtonType/OK (.orElse (.showAndWait dialog) nil))
      (attempt! context
                (fn apply-find-replace []
                  (let [{:keys [document changes]} (tools-extra/find-and-replace
                                                     (document context)
                                                     {:pattern (.getText find-field)
                                                      :replacement (.getText replace-field)
                                                      :regex (.isSelected regex-box)})]
                    (when (pos? (count changes))
                      (commit! context document))
                    (message! context (str (tr context "find-replace") " " (count changes)))))))))

(defn- open-bone-mask-split-dialog! [context]
  (let [doc (document context)
        source-anim (:animation @(:state context))
        selected-bones (vec (or (coll/not-empty (:selected-bones @(:state context)))
                                (when-let [b (:id (selected-bone context doc))] [b])
                                []))]
    (if (or (nil? source-anim) (coll/empty? selected-bones))
      (message! context "Select an animation and at least one bone first.")
      (let [dialog (Dialog.)
            name-field (TextField. (str source-anim "_masked"))
            descendants-box (doto (CheckBox. "Include child bones") (.setSelected true))
            invert-box (CheckBox. "Invert mask")
            content (column [(label (str source-anim " · " (coll/join-to-string ", " selected-bones)))
                             name-field descendants-box invert-box])]
        (.setTitle dialog (tr context "bone-mask-split"))
        (.setContent (.getDialogPane dialog) content)
        (.addAll (.getButtonTypes (.getDialogPane dialog)) ^java.util.Collection [ButtonType/OK ButtonType/CANCEL])
        (when (= ButtonType/OK (.orElse (.showAndWait dialog) nil))
          (change! context
                   (fn split-anim [d]
                     (tools-extra/split-animation-by-bone-mask
                       d
                       {:source-animation source-anim
                        :target-name (.getText name-field)
                        :bone-ids selected-bones
                        :include-descendants (.isSelected descendants-box)
                        :invert (.isSelected invert-box)}))))))))

(defn- draw-order-row [context id]
  (let [order (mapv :id (:slots (sampled-slots context (document context))))
        index (.indexOf ^java.util.List order id)
        title (doto (Label. id) (.setMinWidth 0.0) (.setMaxWidth Double/MAX_VALUE))
        buttons (mapv (fn order-arrow [[suffix title icon-kind delta]]
                        (doto (Button. "")
                          (.setId (str "skeletal-tree-order-" suffix "-" id))
                          (.setContentDisplay ContentDisplay/GRAPHIC_ONLY)
                          (.setGraphic (doto (properties/icon icon-kind) (.setScaleX 0.8) (.setScaleY 0.8)))
                          (.setTooltip (Tooltip. (tr context title)))
                          (.setAccessibleText (tr context title))
                          (.setFocusTraversable false)
                          (ui/add-style! "tree-order-button")
                          (.setDisable (not (< -1 (+ index delta) (count order))))
                          (.setOnAction (ui/event-handler event
                                          (move-draw-order! context id delta)
                                          (.consume event)))))
                      [["up" "move-up" :move-up -1]
                       ["down" "move-down" :move-down 1]])
        box (row (into [(properties/icon :slot) title] buttons))]
    (HBox/setHgrow title Priority/ALWAYS)
    (.setSpacing box 4.0)
    box))

(defn- tree-icon-kind [item active]
  (case (:kind item)
    :root :tree-skeleton
    :bone :bone
    :slot :slot
    :attachment (case (:type item)
                  "mesh" :mesh
                  "linkedmesh" :linkedmesh
                  "path" :path
                  "clipping" :clipping
                  "boundingbox" :boundingbox
                  :region)
    :ik :ik
    :transform :transform
    :path :path
    :physics :physics
    :skin (if active :skin :skin-inactive)
    :animation :tree-animations
    :event :event
    :group (case (:group-kind item)
             :constraints :tree-constraints
             :draw-order :tree-draw-order
             :events :tree-events
             :animations :tree-animations
             :skins :tree-skins
             :tree-group)
    :tree-group))

(defn- tree-dot-button [active fill-hex tooltip-text on-click]
  (let [dot (doto (Circle. 3.4)
              (.setFill (if active (Color/web fill-hex) Color/TRANSPARENT))
              (.setStroke (Color/web (if active fill-hex "#666c76")))
              (.setStrokeWidth 1.25))]
    (doto (Button.)
      (.setFocusTraversable false)
      (.setContentDisplay ContentDisplay/GRAPHIC_ONLY)
      (.setGraphic dot)
      (.setTooltip (Tooltip. tooltip-text))
      (ui/add-style! "tree-dot-button")
      (.setOnAction (ui/event-handler event
                      (on-click)
                      (.consume event))))))

(defn- install-tree-drag! [context]
  (let [^TreeView tree (:tree context)
        gesture (atom nil)
        clear-marker! (fn clear-marker []
                        (when-let [^Node cell (:cell @gesture)]
                          (.setStyle cell "")
                          (.remove (.getStyleClass cell) "tree-drop-target")))
        hit-cell (fn hit-cell [^MouseEvent event pred]
                   (coll/first-where
                     (fn contains-pointer [^javafx.scene.control.TreeCell cell]
                       (let [item (.getItem cell)]
                         (and item
                              (pred item)
                              (.contains (.localToScene cell (.getBoundsInLocal cell))
                                         (.getSceneX event) (.getSceneY event)))))
                     (.lookupAll tree ".tree-cell")))]
    (.setOnMousePressed tree
                        (ui/event-handler event
                          (clear-marker!)
                          (reset! gesture nil)
                          (when (and (= MouseButton/PRIMARY (.getButton ^MouseEvent event))
                                     (not (.isShortcutDown ^MouseEvent event))
                                     (not (.isShiftDown ^MouseEvent event))
                                     (not (:binding @(:state context)))
                                     (not (loop [node (.getTarget event)]
                                            (cond (instance? javafx.scene.control.ButtonBase node) true
                                                  (instance? javafx.scene.control.TreeCell node) false
                                                  (instance? Node node) (recur (.getParent ^Node node))
                                                  :else false))))
                            (when-let [^javafx.scene.control.TreeCell cell
                                       (hit-cell event (fn draggable? [item]
                                                         (or (:draw-order item)
                                                             (and (= "setup" (:mode @(:state context)))
                                                                  (contains? #{:bone :slot} (:kind item))))))]
                              (let [item (.getItem cell)]
                                (reset! gesture {:mode (if (:draw-order item) :draw-order (:kind item))
                                                 :id (:id item)
                                                 :x (.getSceneX ^MouseEvent event)
                                                 :y (.getSceneY ^MouseEvent event)}))))))
    (.setOnMouseDragged tree
                        (ui/event-handler event
                          (when-let [{:keys [mode id x y]} @gesture]
                            (when (> (Math/hypot (- (.getSceneX ^MouseEvent event) x) (- (.getSceneY ^MouseEvent event) y)) 4.0)
                              (clear-marker!)
                              (swap! gesture dissoc :cell :target :target-kind :after)
                              (case mode
                                :draw-order
                                (when-let [^javafx.scene.control.TreeCell cell (hit-cell event :draw-order)]
                                  (let [point (.sceneToLocal cell (.getSceneX ^MouseEvent event) (.getSceneY ^MouseEvent event))
                                        after (> (.getY point) (/ (.getHeight cell) 2.0))]
                                    (.setStyle cell (str "-fx-border-color: #6eb8f0; -fx-border-width: " (if after "0 0 2 0" "2 0 0 0") ";"))
                                    (swap! gesture assoc :cell cell :target (:id (.getItem cell)) :after after)))

                                :bone
                                (when-let [^javafx.scene.control.TreeCell cell
                                           (hit-cell event (fn valid-bone-target? [item]
                                                             (or (= :root (:kind item))
                                                                 (and (= :bone (:kind item)) (not= id (:id item))))))]
                                  (let [target-item (.getItem cell)]
                                    (ui/add-style! cell "tree-drop-target")
                                    (swap! gesture assoc :cell cell :target-kind (:kind target-item)
                                           :target (when (= :bone (:kind target-item)) (:id target-item)))))

                                :slot
                                (when-let [^javafx.scene.control.TreeCell cell
                                           (hit-cell event (fn valid-slot-target? [item] (= :bone (:kind item))))]
                                  (ui/add-style! cell "tree-drop-target")
                                  (swap! gesture assoc :cell cell :target-kind :bone :target (:id (.getItem cell))))

                                nil)
                              (.consume event)))))
    (.setOnMouseReleased tree
                         (ui/event-handler event
                           (let [{:keys [mode id target target-kind after]} @gesture]
                             (clear-marker!)
                             (reset! gesture nil)
                             (case mode
                               :draw-order
                               (when target
                                 (place-draw-order! context id target after)
                                 (.consume event))

                               :bone
                               (when target-kind
                                 (reparent-bone! context id target)
                                 (.consume event))

                               :slot
                               (when target
                                 (move-slot-to-bone! context id target)
                                 (.consume event))

                               nil))))))

(defn- tree-context-menu [context item]
  (let [menu (ContextMenu.)
        setup (= "setup" (:mode @(:state context)))
        add-item! (fn add-menu-item [title icon-kind enabled action]
                    (let [mi (doto (MenuItem. (tr context title))
                               (.setGraphic (properties/icon icon-kind))
                               (.setDisable (not enabled))
                               (.setOnAction (ui/event-handler _ (action))))]
                      (.add (.getItems menu) mi)))]
    (case (:kind item)
      :bone
      (do (add-item! "add-bone" :bone-add setup
                     #(setup-change! context
                                     (fn [d]
                                       (let [id (unique-id (:bones d) "bone")]
                                         (set-selection! context :bone id)
                                         (data/add-bone d {:id id :parent (:id item) :x (double (or (:length (entity (:bones d) (:id item))) 0.0)) :length 80.0})))))
          (add-item! "attach-image" :image-add setup #(do (set-selection! context :bone (:id item)) (attach-image! context)))
          (add-item! "add-ik" :ik-add setup #(do (set-selection! context :bone (:id item)) (add-ik! context)))
          (add-item! "add-transform" :transform setup #(do (set-selection! context :bone (:id item)) (add-transform! context)))
          (add-item! "add-path" :path-add setup #(do (set-selection! context :bone (:id item)) (add-path! context)))
          (add-item! "add-physics" :physics setup #(do (set-selection! context :bone (:id item)) (add-physics! context)))
          (add-item! "tree-toggle-visibility" :use-attachment true #(toggle-bone-visibility! context (:id item)))
          (add-item! "rename" :bone setup #(open-rename-dialog! context :bone (:id item)))
          (add-item! "delete" :delete setup #(do (set-selection! context :bone (:id item)) (delete-selection! context))))

      :slot
      (do (add-item! "tree-toggle-visibility" :use-attachment true #(toggle-slot-visibility! context (:id item)))
          (add-item! "weights" :weights true #(do (set-selection! context :slot (:id item))
                                                  (select-tool! context "weights")
                                                  (swap! (:state context) assoc :rigging-panel :weights :inspector-token nil)))
          (add-item! "rename" :slot setup #(open-rename-dialog! context :slot (:id item)))
          (add-item! "delete" :delete setup #(do (set-selection! context :slot (:id item)) (delete-selection! context))))

      :attachment
      (do (add-item! "tree-toggle-attachment" :use-attachment true #(toggle-tree-attachment! context item))
          (add-item! "delete" :delete setup #(do (select-tree-attachment! context item) (delete-selection! context))))

      :skin
      (do (add-item! "skin-new" :skin-new setup
                     #(change! context (fn [d] (attachments/create-skin d (unique-id (mapv (fn [n] {:id n}) (data/skin-names d)) "skin")))))
          (add-item! "copy-skin" :skin-duplicate setup
                     #(change! context (fn [d] (data/duplicate-skin (data/select-skin d (:id item)) (unique-id (mapv (fn [n] {:id n}) (data/skin-names d)) (str (:id item) "_copy")))))))

      :animation
      (do (add-item! "add-animation" :animation-add true
                     #(change! context (fn [d]
                                         (let [id (unique-id (:animations d) "animation")]
                                           (swap! (:state context) assoc :animation id :time 0.0)
                                           (data/add-animation d {:id id :duration 1.0 :tracks []})))))
          (add-item! "rename" :animation true #(open-rename-dialog! context :animation (:id item)))
          (add-item! "copy-animation" :copy true
                     #(change! context (fn [d]
                                         (let [id (unique-id (:animations d) "copy")]
                                           (swap! (:state context) assoc :animation id)
                                           (data/copy-animation d (:id item) id)))))
          (add-item! "retarget-animation" :animation true #(open-retarget-dialog! context))
          (add-item! "pose-library" :animation true #(open-pose-library-dialog! context))
          (add-item! "bone-mask-split" :animation true #(do (swap! (:state context) assoc :animation (:id item))
                                                            (open-bone-mask-split-dialog! context)))
          (add-item! "remove-animation" :delete (> (count (:animations (document context))) 1)
                     #(change! context (fn [d] (data/remove-animation d (:id item))))))

      :event
      (do (add-item! "event-key" :event-add true
                     #(change! context (fn [d]
                                         (let [d (ensure-animation d)]
                                           (events/set-keyframe d (:id (animation context d))
                                                                {:name (:id item) :time (:time @(:state context) 0.0)})))))
          (add-item! "delete" :delete setup #(do (set-selection! context :event (:id item)) (delete-selection! context))))

      :group
      (case (:group-kind item)
        :animations (add-item! "add-animation" :animation-add true
                               #(change! context (fn [d]
                                                   (let [id (unique-id (:animations d) "animation")]
                                                     (swap! (:state context) assoc :animation id :time 0.0)
                                                     (data/add-animation d {:id id :duration 1.0 :tracks []})))))
        :skins (add-item! "skin-new" :skin-new setup
                          #(change! context (fn [d] (attachments/create-skin d (unique-id (mapv (fn [n] {:id n}) (data/skin-names d)) "skin")))))
        :events (add-item! "add-event" :event-add true
                           #(change! context (fn [d]
                                               (let [name (unique-id (mapv (fn [e] {:id (:name e)}) (events/definitions d)) "event")]
                                                 (set-selection! context :event name)
                                                 (events/add-definition d {:name name :int 0 :float 0.0 :string ""})))))
        nil)

      nil)
    (when (pos? (.size (.getItems menu))) menu)))

(defn install-tree-cells! [context]
  (let [^TreeView tree (:tree context)]
    (.setFixedCellSize tree 24.0)
    (.setCellFactory tree
                     (reify javafx.util.Callback
                       (call [_ _]
                         (let [cell (proxy [javafx.scene.control.TreeCell] []
                                      (updateItem [item empty-cell]
                                        (proxy-super updateItem item empty-cell)
                                        (.setStyle ^Node this "")
                                        (.removeAll (.getStyleClass ^Node this) ^"[Ljava.lang.String;" (into-array String ["tree-cell-group" "tree-cell-dimmed" "tree-drop-target"]))
                                        (.setId ^javafx.scene.control.TreeCell this
                                                (when-not empty-cell (str "skeletal-tree-" (name (:kind item)) "-" (when (:draw-order item) "order-") (:id item))))
                                        (.setText ^javafx.scene.control.TreeCell this
                                                  (when-not (or empty-cell (:draw-order item)) (or (:label item) (:id item))))
                                        (.setTooltip ^javafx.scene.control.TreeCell this
                                                     (when-not empty-cell (Tooltip. (str (:id item)))))
                                        (.setContextMenu ^javafx.scene.control.TreeCell this
                                                         (when-not empty-cell (tree-context-menu context item)))
                                        (.setGraphic ^javafx.scene.control.TreeCell this
                                                     (when-not empty-cell
                                                       (if (:draw-order item)
                                                         (let [box (draw-order-row context (:id item))]
                                                           (.bind (.prefWidthProperty box)
                                                                  (.subtract (.widthProperty ^javafx.scene.control.TreeCell this)
                                                                             (+ 24.0 (* 18.0 (inc (.getTreeItemLevel tree (.getTreeItem ^javafx.scene.control.TreeCell this)))))))
                                                           box)
                                                         (let [state @(:state context)
                                                               doc (document context)
                                                               hidden-bones (hidden-bone-ids doc (:hidden-bones state))
                                                               hidden-slots (or (:hidden-slots state) #{})
                                                               sampled (sampled-slots context doc)
                                                               kind (:kind item)
                                                               id (:id item)
                                                               active-dot
                                                               (case kind
                                                                 :bone
                                                                 (let [visible (not (contains? hidden-bones id))]
                                                                   {:active visible :dimmed (not visible)
                                                                    :node (tree-dot-button visible "#c5d1ab" (tr context "tree-toggle-visibility")
                                                                                           #(toggle-bone-visibility! context id))})
                                                                 :slot
                                                                 (let [slot-data (entity (:slots sampled) id)
                                                                       visible (and (not (contains? hidden-slots id))
                                                                                    (not (contains? hidden-bones (:bone slot-data)))
                                                                                    (some? (:attachment slot-data)))]
                                                                   {:active visible :dimmed (not visible)
                                                                    :node (tree-dot-button visible "#7cd0de" (tr context "tree-toggle-visibility")
                                                                                           #(toggle-slot-visibility! context id))})
                                                                 :attachment
                                                                 (let [slot-data (entity (:slots sampled) (:slot item))
                                                                       active (and (:attachment slot-data)
                                                                                   (= id (get-in slot-data [:attachment :name] (:slot item))))]
                                                                   {:active active :dimmed (not active)
                                                                    :node (tree-dot-button active "#6eb8f0" (tr context "tree-toggle-attachment")
                                                                                           #(toggle-tree-attachment! context item))})
                                                                 :skin
                                                                 (let [active (= (get doc :active-skin "default") id)]
                                                                   {:active active :dimmed (not active)
                                                                    :node (tree-dot-button active "#7ecbd9" (tr context "active-skin")
                                                                                           #(do (change! context (fn [d] (data/select-skin d id)))
                                                                                                (swap! (:state context) assoc :rigging-panel :skins :inspector-token nil)))})
                                                                 :animation
                                                                 (let [active (= (:animation state) id)]
                                                                   {:active active :dimmed (not active)
                                                                    :node (tree-dot-button active "#95d17d" (tr context "animations")
                                                                                           #(do (swap! (:state context) assoc :animation id :time 0.0 :preview-time 0.0 :mix-transition nil :mixer-enabled false :mixer-state nil :mixer-sample nil :playing false :selected-key nil :selected-keys #{})
                                                                                                (set-mode! context "animate")))})
                                                                 nil)
                                                               icon (properties/icon (tree-icon-kind item (if active-dot (:active active-dot) true)))]
                                                           (when (contains? #{:group :root} kind)
                                                             (ui/add-style! ^Node this "tree-cell-group"))
                                                           (when (:dimmed active-dot)
                                                             (ui/add-style! ^Node this "tree-cell-dimmed"))
                                                           (if-let [dot (:node active-dot)]
                                                             (doto (HBox. 3.0)
                                                               (.setAlignment Pos/CENTER_LEFT)
                                                               (-> .getChildren (.addAll ^"[Ljavafx.scene.Node;" (into-array Node [dot icon]))))
                                                             icon)))))))]
                           (.addEventFilter cell MouseEvent/MOUSE_CLICKED
                             (ui/event-handler event
                               (when (and (= MouseButton/PRIMARY (.getButton ^MouseEvent event))
                                          (= 2 (.getClickCount ^MouseEvent event))
                                          (not (loop [node (.getTarget event)]
                                                 (cond (instance? javafx.scene.control.ButtonBase node) true
                                                       (instance? javafx.scene.control.TreeCell node) false
                                                       (instance? Node node) (recur (.getParent ^Node node))
                                                       :else false))))
                                 (when-let [item (.getItem ^javafx.scene.control.TreeCell cell)]
                                   (case (:kind item)
                                     :attachment (do (toggle-tree-attachment! context item) (.consume event))
                                     :skin (do (change! context #(data/select-skin % (:id item)))
                                               (swap! (:state context) assoc :rigging-panel :skins :inspector-token nil)
                                               (.consume event))
                                     :animation (do (swap! (:state context) assoc :animation (:id item) :time 0.0 :preview-time 0.0 :playing false)
                                                    (set-mode! context "animate")
                                                    (.consume event))
                                     nil)))))
                           cell))))
    (install-tree-drag! context)))

(defn- build-hierarchy-pane [context-fn context-base state ^TreeView tree ^TextField search]
  (let [title (doto (Label. (tr context-base "hierarchy"))
                (.setMinWidth 0.0)
                (.setMaxWidth Double/MAX_VALUE))
        filter-btn (doto (identify! (Button.) "tree-filter")
                     (.setFocusTraversable false)
                     (.setContentDisplay ContentDisplay/GRAPHIC_ONLY)
                     (.setGraphic (properties/icon :filter))
                     (.setTooltip (Tooltip. (tr context-base "tree-filter")))
                     (.setAccessibleText (tr context-base "tree-filter")))
        refresh-filter-btn! (fn refresh-filter-btn []
                              (let [active (boolean (seq (:tree-filters @state)))]
                                (.setGraphic filter-btn (properties/icon (if active :filter-active :filter)))
                                (if active
                                  (when-not (.contains (.getStyleClass filter-btn) "tree-filter-active")
                                    (.add (.getStyleClass filter-btn) "tree-filter-active"))
                                  (.remove (.getStyleClass filter-btn) "tree-filter-active"))))
        _ (refresh-filter-btn!)
        filter-menu (ContextMenu.)
        _ (.setOnAction filter-btn
                        (ui/event-handler _
                          (.clear (.getItems filter-menu))
                          (let [hidden (or (:tree-filters @state) #{})]
                            (doseq [[k label-key] [[:slots "slots"]
                                                   [:attachments "attachments"]
                                                   [:constraints "constraints"]
                                                   [:draw-order "draw-order"]
                                                   [:events "events"]
                                                   [:animations "animations"]
                                                   [:skins "skins"]]]
                              (let [item (doto (CheckMenuItem. (tr context-base label-key))
                                           (.setSelected (not (contains? hidden k))))]
                                (.setOnAction item
                                              (ui/event-handler event
                                                (let [show (.isSelected ^CheckMenuItem (.getSource event))]
                                                  (swap! state update :tree-filters
                                                         (fn update-filters [current]
                                                           (let [current (or current #{})]
                                                             ((if show disj conj) current k))))
                                                  (refresh-filter-btn!)
                                                  (refresh-tree! (context-fn) (document (context-fn))))))
                                (.add (.getItems filter-menu) item)))
                            (.add (.getItems filter-menu) (SeparatorMenuItem.))
                            (let [reset-item (doto (MenuItem. (tr context-base "tree-filter-reset"))
                                               (.setDisable (empty? hidden))
                                               (.setOnAction (ui/event-handler _
                                                               (swap! state assoc :tree-filters #{})
                                                               (refresh-filter-btn!)
                                                               (refresh-tree! (context-fn) (document (context-fn))))))]
                              (.add (.getItems filter-menu) reset-item)))
                          (.show filter-menu filter-btn Side/BOTTOM 0.0 2.0)))
        expand-btn (doto (identify! (Button.) "tree-expand")
                     (.setFocusTraversable false)
                     (.setContentDisplay ContentDisplay/GRAPHIC_ONLY)
                     (.setGraphic (properties/icon :expand-all))
                     (.setTooltip (Tooltip. (tr context-base "tree-expand-all")))
                     (.setAccessibleText (tr context-base "tree-expand-all"))
                     (.setOnAction (ui/event-handler _ (set-tree-expanded! tree true))))
        collapse-btn (doto (identify! (Button.) "tree-collapse")
                       (.setFocusTraversable false)
                       (.setContentDisplay ContentDisplay/GRAPHIC_ONLY)
                       (.setGraphic (properties/icon :collapse-all))
                       (.setTooltip (Tooltip. (tr context-base "tree-collapse-all")))
                       (.setAccessibleText (tr context-base "tree-collapse-all"))
                       (.setOnAction (ui/event-handler _ (set-tree-expanded! tree false))))
        lock-btn (doto (identify! (ToggleButton.) "tree-lock")
                   (.setFocusTraversable false)
                   (.setSelected (boolean (:tree-locked @state)))
                   (.setContentDisplay ContentDisplay/GRAPHIC_ONLY)
                   (.setGraphic (properties/icon (if (:tree-locked @state) :lock-closed :lock-open)))
                   (.setTooltip (Tooltip. (tr context-base "tree-lock")))
                   (.setAccessibleText (tr context-base "tree-lock"))
                   (.setOnAction (ui/event-handler event
                                   (let [locked (.isSelected ^ToggleButton (.getSource event))]
                                     (.setGraphic ^ToggleButton (.getSource event) (properties/icon (if locked :lock-closed :lock-open)))
                                     (swap! state assoc :tree-locked locked)))))
        heading (doto (row [(properties/icon :tree-hierarchy) title filter-btn expand-btn collapse-btn lock-btn])
                  (ui/add-style! "tree-heading"))
        clear-btn (doto (identify! (Button.) "tree-search-clear")
                    (.setFocusTraversable false)
                    (.setContentDisplay ContentDisplay/GRAPHIC_ONLY)
                    (.setGraphic (doto (properties/icon :clear) (.setScaleX 0.78) (.setScaleY 0.78)))
                    (.setTooltip (Tooltip. (tr context-base "tree-clear-search")))
                    (.setAccessibleText (tr context-base "tree-clear-search"))
                    (.setVisible false)
                    (.setManaged false)
                    (.setOnAction (ui/event-handler _ (.setText search ""))))
        search-box (doto (row [(doto (properties/icon :search) (.setScaleX 0.88) (.setScaleY 0.88)) search clear-btn])
                     (ui/add-style! "tree-search-box"))
        search-row (doto (VBox. (into-array Node [search-box]))
                     (ui/add-style! "tree-search-row"))
        new-bone (properties/icon-button!
                   (button context-base "tree-new-bone" "add-bone"
                           #(setup-change! (context-fn)
                                           (fn [d]
                                             (let [bone (or (selected-bone (context-fn) d) (first (:bones d)))
                                                   id (unique-id (:bones d) "bone")]
                                               (set-selection! (context-fn) :bone id)
                                               (data/add-bone d {:id id :parent (:id bone) :x (double (or (:length bone) 0.0)) :length 80.0})))))
                   :bone-add)
        attach-image (properties/icon-button!
                       (button context-base "tree-attach-image" "attach-image" #(attach-image! (context-fn)))
                       :image-add)
        new-constraint (doto (identify! (MenuButton.) "tree-new-constraint")
                         (.setFocusTraversable false)
                         (.setContentDisplay ContentDisplay/GRAPHIC_ONLY)
                         (.setGraphic (properties/icon :ik-add))
                         (.setTooltip (Tooltip. (tr context-base "tree-new-constraint")))
                         (.setAccessibleText (tr context-base "tree-new-constraint"))
                         (ui/add-style! "tree-footer-menu"))
        _ (doseq [[title-key icon-kind action] [["add-ik" :ik #(add-ik! (context-fn))]
                                                ["add-transform" :transform #(add-transform! (context-fn))]
                                                ["add-path" :path #(add-path! (context-fn))]
                                                ["add-physics" :physics #(add-physics! (context-fn))]]]
            (.add (.getItems new-constraint)
                  (doto (MenuItem. (tr context-base title-key))
                    (.setGraphic (properties/icon icon-kind))
                    (.setOnAction (ui/event-handler _ (action))))))
        new-event (properties/icon-button!
                    (button context-base "tree-new-event" "add-event"
                            (fn add-event []
                              (change! (context-fn)
                                       (fn [doc]
                                         (let [name (unique-id (mapv #(assoc % :id (:name %)) (events/definitions doc)) "event")]
                                           (set-selection! (context-fn) :event name)
                                           (events/add-definition doc {:name name :int 0 :float 0.0 :string ""}))))))
                    :event-add)
        new-animation (properties/icon-button!
                        (button context-base "tree-new-animation" "add-animation"
                                #(change! (context-fn)
                                          (fn [d]
                                            (let [id (unique-id (:animations d) "animation")]
                                              (swap! state assoc :animation id :time 0.0)
                                              (data/add-animation d {:id id :duration 1.0 :tracks []})))))
                        :animation-add)
        delete-btn (doto (properties/icon-button!
                           (button context-base "tree-delete" "delete" #(delete-selection! (context-fn)))
                           :delete)
                     (ui/add-style! "inspector-icon-danger"))
        footer-spacer (Region.)
        footer (doto (row [(properties/icon-group [new-bone attach-image new-constraint new-event new-animation])
                           footer-spacer
                           (properties/icon-group [delete-btn])])
                 (ui/add-style! "tree-footer-bar"))
        pane (doto (identify! (column [heading search-row tree footer]) "hierarchy-pane")
               (.setSpacing 0.0)
               (.setMinHeight 0.0)
               (-> .getStylesheets (.add (or (when-let [root (:root context-base)] (ui/user-data root ::inspector-stylesheet))
                                             (str (io/resource "skeletal-animation-inspector.css"))))))]
    (HBox/setHgrow title Priority/ALWAYS)
    (HBox/setHgrow search Priority/ALWAYS)
    (HBox/setHgrow footer-spacer Priority/ALWAYS)
    (.addListener (.focusedProperty search)
                  (reify ChangeListener
                    (changed [_ _ _ focused]
                      (if focused
                        (when-not (.contains (.getStyleClass search-box) "tree-search-focused")
                          (.add (.getStyleClass search-box) "tree-search-focused"))
                        (.remove (.getStyleClass search-box) "tree-search-focused")))))
    (.addListener (.textProperty search)
                  (reify ChangeListener
                    (changed [_ _ _ value]
                      (let [has-text (not (string/blank? value))]
                        (.setVisible clear-btn has-text)
                        (.setManaged clear-btn has-text))
                      (swap! state assoc :tree-search value)
                      (refresh-tree! (context-fn) (document (context-fn))))))
    {:pane pane
     :setup-controls [new-bone attach-image new-constraint delete-btn]}))

(defn- make-view [^AnchorPane parent resource-node {:keys [workspace project localization ^Tab tab]}]
  (let [doc (g/node-value resource-node :document)
        state (atom {:selected-attachment nil :tree-selection nil :selected-kind :bone :selected (:id (first (:bones doc))) :mode "setup" :tool "move" :previous-tool "rotate" :coordinate-space "parent" :auto-key true
                     :animation (:id (first (:animations doc))) :mix-enabled false :mix-alpha 1.0 :mix-duration 0.25 :preview-time 0.0 :time 0.0 :fps 60.0 :speed 1.0 :loop true :playing false
                     :selected-keys #{} :key-scale 1.0 :property "rotation" :interpolation "linear" :show-bones true :vertex 0 :vertices #{} :weight 1.0
                     :mesh-mode "modify" :brush-mode "direct" :brush-radius 40.0 :brush-strength 0.25 :locked-bones #{}
                     :zoom 1.0 :pan-x 300.0 :pan-y 300.0 :timeline-zoom 1.0 :timeline-pan 0.0})
        _ (when (:editor-view doc) (swap! state merge (project/view-settings doc) {:auto-fit false :fitted true}))
        root (doto (identify! (BorderPane.) "workspace") (.setMinSize 0.0 0.0))
        background (doto (Canvas. 600.0 400.0) (.setMouseTransparent true))
        renderer (render/make-renderer)
        canvas (identify! (Canvas. 600.0 400.0) "canvas")
        viewport (identify! (StackPane.) "viewport")
        tree (doto (identify! (TreeView.) "tree") (.setMinWidth 0.0))
        inspector (doto (identify! (VBox. 6.0) "inspector") (.setPadding (Insets. 8.0)) (.setMinWidth 0.0))
        status (identify! (Label.) "status")
        event-log (identify! (ListView.) "event-log")
        timeline (identify! (Canvas. 600.0 143.0) "timeline")
        timeline-pane (StackPane. (into-array Node [timeline]))
        time-label (identify! (Label. "0.000 s") "time")
        context-base {:resource-node resource-node :project project :workspace workspace :localization localization :state state
                      :project-root (workspace/project-directory workspace) :root root :canvas canvas :background background :renderer renderer :viewport viewport
                      :tree tree :inspector inspector :status status :event-log event-log :timeline timeline :timeline-pane timeline-pane
                      :time-label time-label :selection-outlines (atom {}) :images (atom {}) :preview-cache (atom {}) :pose-cache (atom nil) :mix-cache (atom nil) :ghost-cache (atom nil) :workspace-cache (atom nil) :waveform-cache (atom nil)
                      :audio (audio/make-player (workspace/project-directory workspace) (fn report-audio-error [text] (.setText ^Label status text)))}
        context-ref (atom context-base)
        context #(deref context-ref)
        play-button (button context-base "play" "play"
                            #(do (change! (context) ensure-animation)
                                 (swap! state (fn [s] (assoc s :playing (not (:playing s)) :mode "animate" :last-clock nil)))))
        mode-choice (choice "mode" ["setup" "animate"] "setup"
                            #(when-not (:refreshing @state)
                               (when (= "animate" %) (change! (context) ensure-animation))
                               (swap! state (fn change-mode [state]
                                              (cond-> (assoc state :mode % :playing false :inspector-token nil)
                                                (= "animate" %) (assoc :mesh-mode "modify")
                                                (and (= "animate" %) (= "create" (:tool state))) (assoc :tool "move"))))))
        tool-choice (choice "tool" ["move" "rotate" "scale" "shear" "mesh" "weights" "path" "pose" "create"] "move"
                            #(when-not (:refreshing @state) (select-tool! (context) %)))
        animation-choice (choice "animation" (mapv :id (:animations doc)) (:animation @state)
                                 #(when-not (:refreshing @state) (swap! state assoc :animation % :time 0.0 :preview-time 0.0 :mix-transition nil :mixer-enabled false :mixer-sample nil :playing false :selected-key nil :selected-keys #{})))
        mix-overlay-choice (choice "mix-overlay" (mapv :id (:animations doc)) nil
                                   #(when-not (:refreshing @state)
                                      (swap! state assoc :mix-overlay % :mix-transition nil)))
        mix-tools (column [(label (tr context-base "mix-preview"))
                           (row [(label (tr context-base "mix-overlay")) mix-overlay-choice])
                           (row [(label (tr context-base "mix-alpha"))
                                 (number-field "mix-alpha" 1.0 #(swap! state assoc :mix-alpha (max 0.0 (min 1.0 %))))])
                           (row [(label (tr context-base "mix-duration"))
                                 (number-field "mix-duration" 0.25 #(swap! state assoc :mix-duration (max 0.0 %)))])])
        mixer-tools (column [(label (tr context-base "mixer-tracks"))
                             (row [(label (tr context-base "mixer-index")) (number-field "mixer-index" 1.0 #(swap! state assoc :mixer-index (long (max 0 (min 1023 %)))))])
                             (choice "mixer-blend" ["replace" "add"] "replace" #(swap! state assoc :mixer-blend %))
                             (row [(label (tr context-base "mixer-speed")) (number-field "mixer-speed" 1.0 #(swap! state assoc :mixer-speed (max 0.0 %)))])
                             (row [(label (tr context-base "mixer-delay")) (number-field "mixer-delay" 0.0 #(swap! state assoc :mixer-delay %))])
                             (row [(label (tr context-base "mixer-start")) (number-field "mixer-start" 0.0 #(swap! state assoc :mixer-start %))])
                             (row [(label (tr context-base "mixer-end"))
                                   (doto (identify! (TextField.) "mixer-end")
                                     (.setPromptText (tr context-base "mixer-end-auto"))
                                     (.setOnAction (ui/event-handler event
                                                     (attempt! (context)
                                                               (fn set-range-end []
                                                                 (let [text (.getText ^TextField (.getSource event))]
                                                                   (swap! state assoc :mixer-end
                                                                          (when-not (string/blank? text) (Double/parseDouble text)))))))))])
                             (row (mapv (fn [id]
                                          (doto (identify! (CheckBox. (tr context-base id)) id)
                                            (.setOnAction (ui/event-handler event
                                                            (swap! state assoc (keyword id) (.isSelected ^CheckBox (.getSource event)))))))
                                        ["mixer-reverse" "mixer-hold" "mixer-shortest"]))
                             (let [^TextField mask-field (doto (identify! (TextField. (str (or (:mixer-bone-mask @state) ""))) "mixer-bone-mask")
                                                           (.setPromptText (tr context-base "mixer-bone-mask-hint"))
                                                           (.setOnAction (ui/event-handler event
                                                                           (swap! state assoc :mixer-bone-mask (.getText ^TextField (.getSource event))))))]
                               (.addListener (.textProperty mask-field)
                                             (reify ChangeListener (changed [_ _ _ v] (swap! state assoc :mixer-bone-mask (str v)))))
                               (column [(row [(label (tr context-base "mixer-bone-mask"))
                                              mask-field
                                              (button context-base "mixer-bone-mask-selected" "mixer-bone-mask-selected"
                                                      (fn fill-selected-mask []
                                                        (let [ctx (context)
                                                              doc (document ctx)
                                                              bones (vec (or (coll/not-empty (:selected-bones @state))
                                                                             (when-let [b (:id (selected-bone ctx doc))] [b])
                                                                             []))
                                                              text (coll/join-to-string ", " bones)]
                                                          (.setText mask-field text)
                                                          (swap! state assoc :mixer-bone-mask text))))])
                                        (doto (identify! (CheckBox. (tr context-base "mixer-include-descendants")) "mixer-include-descendants")
                                          (.setSelected (boolean (:mixer-include-descendants @state true)))
                                          (.setOnAction (ui/event-handler event
                                                          (swap! state assoc :mixer-include-descendants (.isSelected ^CheckBox (.getSource event))))))]))
                             (button context-base "mixer-fade" "mixer-fade" #(mixer-command! (context) :fade))
                             (row [(button context-base "mixer-set" "mixer-set" #(mixer-command! (context) :set))
                                   (button context-base "mixer-queue" "mixer-queue" #(mixer-command! (context) :queue))
                                   (button context-base "mixer-clear" "mixer-clear" #(mixer-command! (context) :clear))])
                             (button context-base "mixer-stop" "mixer-stop" #(swap! state assoc :mixer-enabled false :playing false :mixer-state nil :mixer-sample nil))])
        skin-choice (choice "skin" (data/skin-names doc) (get doc :active-skin "default")
                            #(when (and % (not (:refreshing @state)))
                               (swap! state assoc :playing false :selected-key nil :selected-keys #{} :vertices #{} :vertex 0 :edge-start nil)
                               (change! (context) (fn [d] (data/select-skin d %)))))
        duration-field (number-field "duration" (or (:duration (first (:animations doc))) 1.0)
                                     #(when-not (:refreshing @state)
                                        (change! (context) (fn [d] (data/update-animation d (:animation @state) {:duration %})))))
        property-choice (choice "property" transform-properties "rotation"
                                (fn select-key-property [property]
                                  (when-not (:refreshing @state)
                                    (swap! state assoc :property property :selected-key nil :selected-keys #{})
                                    (when-let [event (:event (coll/first-where #(= property (navigation/channel-id %))
                                                                               (timeline-tracks (context) (document (context)))))]
                                      (set-selection! (context) :event event)
                                      (swap! state assoc :last-document nil)))))
        interpolation-choice (choice "interpolation" ["linear" "stepped" "bezier"] "linear"
                                     #(when-not (:refreshing @state) (set-curve! (context) %)))
        import-path (identify! (TextField.) "import-path")
        export-path (identify! (TextField. "skeleton_export") "export-path")
        export-status (doto (identify! (label "") "export-compatibility") (.setWrapText true) (.setMaxWidth 420.0))
        toolbar (tool-strip [mode-choice
                             tool-choice
                             (button context-base "fit" "fit" #(do (swap! state assoc :auto-fit true) (fit! (context))))
                             (doto (identify! (CheckBox. (tr context-base "bones")) "show-bones")
                               (.setSelected true)
                               (.setOnAction (ui/event-handler event (swap! state assoc :show-bones (.isSelected ^CheckBox (.getSource event))))))
                             (Separator. Orientation/VERTICAL)
                             import-path
                             (button context-base "import" "import"
                                     #(when-let [file (if (string/blank? (.getText import-path))
                                                        (dialogs/make-file-dialog (tr (context) "import")
                                                                                  [["Spine / DragonBones / PSD" "*.spine" "*.json" "*.spinejson" "*.skel" "*.dbbin" "*.dbproj" "*.psd" "*.psb"]
                                                                                   ["Spine project / JSON / Binary" "*.spine" "*.json" "*.spinejson" "*.skel"]
                                                                                   ["DragonBones Project / JSON / Binary" "*.dbproj" "*.json" "*.dbbin"]
                                                                                   ["Photoshop PSD / PSB" "*.psd" "*.psb"]]
                                                                                  (io/file (:project-root (context)) "skeleton.json") (.getWindow (.getScene root)))
                                                        (io/file (.getText import-path)))]
                                        (import-file! (context) file)))
                             export-path
                             (row [(label (tr context-base "export-format"))
                                   (choice "export-format" ["json" "skel"] (or (:export-format @state) "json")
                                           #(swap! state assoc :export-format %))])
                             (doto (identify! (CheckBox. (tr context-base "export-two-color-material")) "export-two-color-material")
                               (.setSelected (boolean (:export-two-color-material @state)))
                               (.setOnAction (ui/event-handler event (swap! state assoc :export-two-color-material (.isSelected ^CheckBox (.getSource event))))))
                             (doto (identify! (CheckBox. (tr context-base "export-runtime-helper")) "export-runtime-helper")
                               (.setSelected (boolean (:export-runtime-helper @state)))
                               (.setOnAction (ui/event-handler event (swap! state assoc :export-runtime-helper (.isSelected ^CheckBox (.getSource event))))))
                             (doto (identify! (CheckBox. (tr context-base "export-native-extension")) "export-native-extension")
                               (.setSelected (boolean (:export-native-extension @state)))
                               (.setOnAction (ui/event-handler event (swap! state assoc :export-native-extension (.isSelected ^CheckBox (.getSource event))))))
                             (doto (identify! (CheckBox. (tr context-base "export-create-go-bones")) "export-create-go-bones")
                               (.setSelected (not (false? (:export-create-go-bones @state))))
                               (.setOnAction (ui/event-handler event (swap! state assoc :export-create-go-bones (.isSelected ^CheckBox (.getSource event))))))
                             export-status
                             (button context-base "save-spine" "save-spine" #(save-native-project! (context) (.getText export-path)))
                             (button context-base "export" "export"
                                     #(export-game-resources! (context) (.getText export-path)))
                             (button context-base "export-batch-workspace" "export-batch-workspace"
                                     #(export-workspace-batch-ui! (context) (.getText export-path)))])
        texture-tools (texture-view/make-controls
                        {:document (fn texture-document [] (document (context)))
                         :inventory (fn texture-inventory [] (animation-io/texture-inventory (document (context)) (:project-root (context))))
                         :apply (fn apply-texture-scale [factor]
                                  (change! (context) #(textures/set-scale % factor)))
                         :translate (fn texture-translate [key] (tr (context) key))})
        texture-menu (doto (identify! (MenuButton. (tr context-base "texture-output")) "texture-output-menu")
                       (.setFocusTraversable false)
                       (-> .getItems (.add (settings-menu-item (:root texture-tools) 420.0))))
        hierarchy-tools (row [(button context-base "add-bone" "add-bone"
                                      #(setup-change! (context)
                                                      (fn [d] (let [id (unique-id (:bones d) "bone") bone (selected-bone (context) d)]
                                                                (set-selection! (context) :bone id)
                                                                (data/add-bone d {:id id :parent (:id bone) :x (double (or (:length bone) 0.0)) :length 80.0})))))
                              (button context-base "attach-image" "attach-image" #(attach-image! (context)))
                              (button context-base "delete" "delete" #(delete-selection! (context)))])

        constraint-tools (row [(button context-base "add-ik" "add-ik" #(add-ik! (context)))
                               (button context-base "add-transform" "add-transform" #(add-transform! (context)))
                               (button context-base "add-path" "add-path" #(add-path! (context)))
                               (button context-base "add-physics" "add-physics" #(add-physics! (context)))
                               (button context-base "add-event" "add-event"
                                       (fn add-event []
                                         (change! (context)
                                                  (fn [doc]
                                                    (let [name (unique-id (mapv #(assoc % :id (:name %)) (events/definitions doc)) "event")]
                                                      (set-selection! (context) :event name)
                                                      (events/add-definition doc {:name name :int 0 :float 0.0 :string ""}))))))])
        search (doto (identify! (TextField.) "tree-search") (.setMinWidth 0.0) (.setPromptText (tr context-base "search-hierarchy")))
        hierarchy (build-hierarchy-pane context context-base state tree search)
        left ^VBox (:pane hierarchy)
        right (doto (identify! (ScrollPane. inspector) "inspector-scroll") (.setFitToWidth true)
                    (.setHbarPolicy ScrollPane$ScrollBarPolicy/NEVER) (.setMinWidth 0.0))
        side (doto (VBox. 2.0) (.setMinHeight 0.0))
        current-frame (number-field "current-frame" 0.0
                                    (fn set-current-frame [frame]
                                      (let [time (/ (max 0.0 frame) (:fps @state))]
                                        (swap! state assoc :time time :preview-time time :playing false))))
        playback (tool-strip [play-button (button context-base "rewind" "rewind" #(swap! state assoc :time 0.0 :preview-time 0.0 :mix-transition nil :playing false))
                              (label (tr context-base "current-frame")) current-frame time-label
                              (button context-base "copy-keys" "copy-keys" #(copy-keys! (context)))
                              (button context-base "paste-keys" "paste-keys" #(paste-keys! (context)))
                              (button context-base "delete-key" "delete-key" #(delete-key! (context)))])
        clip-name-field (text-field "clip-name" (:animation @state)
                                    #(attempt! (context)
                                               (fn [] (change! (context) (fn [doc] (data/update-animation doc (:animation @state) {:id %})))
                                                 (swap! state assoc :animation %))))
        clip-tools (tool-strip [(label (tr context-base "clip-name")) clip-name-field
                                (button context-base "add-animation" "add-animation"
                                        #(change! (context) (fn [d] (let [id (unique-id (:animations d) "animation")]
                                                                      (swap! state assoc :animation id :time 0.0)
                                                                      (data/add-animation d {:id id :duration 1.0 :tracks []})))))
                                (label (tr context-base "duration")) duration-field property-choice interpolation-choice
                                (button context-base "key" "key" #(set-key! (context)))
                                (button context-base "copy-animation" "copy-animation"
                                        #(change! (context) (fn [d] (let [clip (animation (context) d)
                                                                          id (unique-id (:animations d) "copy")]
                                                                      (swap! state assoc :animation id)
                                                                      (data/copy-animation d (:id clip) id)))))
                                (button context-base "remove-animation" "remove-animation"
                                        #(change! (context) (fn [d] (data/remove-animation d (:animation @state)))))
                                (doto (identify! (CheckBox. (tr context-base "loop")) "loop")
                                  (.setSelected true)
                                  (.setOnAction (ui/event-handler event (swap! state assoc :loop (.isSelected ^CheckBox (.getSource event))))))
                                (doto (identify! (CheckBox. (tr context-base "work-area-loop")) "work-area-loop")
                                  (.setSelected (boolean (:loop-range-enabled @state)))
                                  (.setOnAction (ui/event-handler event
                                                  (let [on? (.isSelected ^CheckBox (.getSource event))
                                                        dur (double (or (:duration (animation (context) (document (context)))) 1.0))]
                                                    (swap! state assoc :loop-range-enabled on?
                                                           :loop-start (double (or (:loop-start @state) 0.0))
                                                           :loop-end (double (or (:loop-end @state) dur)))))))
                                (label (tr context-base "work-area-in"))
                                (number-field "work-area-in" 0.0 #(swap! state assoc :loop-start (max 0.0 %)))
                                (label (tr context-base "work-area-out"))
                                (number-field "work-area-out" 1.0 #(swap! state assoc :loop-end (max 0.001 %)))
                                (label "FPS") (number-field "fps" 60.0 #(swap! state assoc :fps (max 1.0 (min 240.0 %))))
                                (button context-base "warnings" "warnings"
                                        #(message! (context) (coll/join-to-string " · " (into (vec (:warnings (document (context)))) (:preview-warnings @state)))))])
        curve (make-curve-view context)
        timeline-scroll (doto (ScrollPane. timeline-pane)
                          (.setFocusTraversable false)
                          (.setFitToWidth true) (.setFitToHeight true)
                          (.setHbarPolicy ScrollPane$ScrollBarPolicy/NEVER))
        event-content (column [(row [(label (tr context-base "event-log"))
                                     (button context-base "clear-event-log" "clear-event-log"
                                             #(swap! state assoc :event-log []))])
                               (doto (label (tr context-base "event-log-notice")) (.setWrapText true))
                               event-log])
        timeline-tabs (doto (identify! (TabPane. (into-array Tab [(doto (Tab. (tr context-base "timeline") timeline-scroll)
                                                                    (.setGraphic (doto (javafx.scene.shape.SVGPath.)
                                                                                   (.setContent "M2 2 L2 14 M7 2 L7 14 M12 2 L12 14 M0 5 L14 5 M0 10 L14 10")
                                                                                   (.setFill Color/TRANSPARENT) (.setStroke (Color/web "#b4b4b4")) (.setStrokeWidth 1.0))))
                                                                  (doto (Tab. (tr context-base "curves") (:node curve))
                                                                    (.setGraphic (doto (javafx.scene.shape.SVGPath.)
                                                                                   (.setContent "M1 12 L5 7 L9 9 L14 2 M1 3 L5 3 M9 13 L14 13")
                                                                                   (.setFill Color/TRANSPARENT) (.setStroke (Color/web "#8fce50")) (.setStrokeWidth 1.5))))
                                                                  (Tab. (tr context-base "mixer-tab"))
                                                                  (Tab. (tr context-base "event-log") event-content)])) "timeline-tabs")
                        (.setMinWidth 0.0)
                        (.setTabClosingPolicy TabPane$TabClosingPolicy/UNAVAILABLE))
        batch-tools
        (tool-strip
          [(button context-base "copy-keys" "copy-keys" #(copy-keys! (context)))
           (button context-base "paste-keys" "paste-keys" #(paste-keys! (context)))
           (button context-base "reverse-keys" "reverse-keys"
                   (fn []
                     (let [refs (selected-key-refs (context) (document (context)))
                           times (mapv :time refs)]
                       (when (pos? (count times))
                         (let [start (reduce min times) end (reduce max times)]
                           (batch-keys! (context)
                                        (fn [doc id refs] (timeline/reverse-keys doc id refs start end {}))
                                        (fn [time] (- (+ start end) time))))))))
           (button context-base "snap-keys" "snap-keys"
                   (fn []
                     (let [fps (:fps @state)]
                       (batch-keys! (context)
                                    (fn [doc id refs] (timeline/snap-keys doc id refs fps {}))
                                    (fn [time] (/ (Math/round (* time fps)) fps))))))
           (label (tr context-base "key-scale"))
           (number-field "key-scale" 1.0 #(swap! state assoc :key-scale %))
           (button context-base "scale-keys" "scale-keys"
                   (fn []
                     (let [pivot (:time @state) factor (:key-scale @state)]
                       (batch-keys! (context)
                                    (fn [doc id refs] (timeline/scale-keys doc id refs pivot factor {}))
                                    (fn [time] (+ pivot (* factor (- time pivot))))))))])
        key-filter (text-field "key-filter" "" #(swap! state assoc :key-filter %))
        repeat-tools (tool-strip [(label (tr context-base "match-keys")) key-filter
                                  (button context-base "match-keys" "match-keys"
                                          #(swap! state assoc :selected-key nil :selected-keys
                                                  (set (timeline/matching-refs (document (context)) (:animation @state) {:query (.getText key-filter)}))))
                                  (label (tr context-base "repeat-count"))
                                  (number-field "repeat-count" 1.0 #(swap! state assoc :repeat-count (long (max 1 (min 1000 %)))))
                                  (label (tr context-base "repeat-interval"))
                                  (number-field "repeat-interval" 1.0 #(swap! state assoc :repeat-interval (max 0.001 %)))
                                  (button context-base "repeat-keys" "repeat-keys"
                                          #(batch-keys! (context)
                                                        (fn [d id refs] (timeline/repeat-keys d id refs (:repeat-count @state 1) (:repeat-interval @state 1.0) {})) nil))])
        file-menu (doto (identify! (MenuButton. (tr context-base "project-menu")) "project-menu")
                    (.setFocusTraversable false))
        workspace-choice (choice "skeleton-choice" (mapv :name (project/documents doc)) (:name doc)
                                 (fn choose-skeleton [name]
                                   (when (and name (not (:refreshing @state)) (not= name (:name (document (context)))))
                                     (switch-workspace! (context) #(project/select % name)))))
        workspace-name (text-field "skeleton-name" (:name doc) (fn rename-skeleton [name] (switch-workspace! (context) #(project/rename-active % name))))
        workspace-tools (column [(label (tr context-base "skeletons")) workspace-name
                                 (row [(button context-base "add-skeleton" "add-skeleton"
                                               #(switch-workspace! (context) (fn [d] (project/add d (unique-id (mapv (fn [s] {:id (:name s)}) (project/documents d)) "skeleton")))))
                                       (button context-base "remove-skeleton" "remove-skeleton" #(switch-workspace! (context) project/remove-active))])])
        export-format (choice "preview-format" ["png" "gif" "avi" "mp4" "webm" "sheet" "atlas"] "png" (fn ignore-format [_]))
        preview-path (identify! (TextField. "skeleton_preview") "preview-path")
        preview-width (number-field "preview-width" 512.0 #(swap! state assoc :export-width (long (max 1 (min 4096 %)))))
        preview-height (number-field "preview-height" 512.0 #(swap! state assoc :export-height (long (max 1 (min 4096 %)))))
        preview-tools (column [(label (tr context-base "export-preview")) preview-path export-format
                               (row [(label (tr context-base "width")) preview-width (label (tr context-base "height")) preview-height])
                               (row [(doto (identify! (CheckBox. (tr context-base "atlas-trim")) "atlas-trim")
                                       (.setSelected (boolean (:atlas-trim @state)))
                                       (.setOnAction (ui/event-handler event (swap! state assoc :atlas-trim (.isSelected ^CheckBox (.getSource event))))))
                                     (doto (identify! (CheckBox. (tr context-base "atlas-rotate")) "atlas-rotate")
                                       (.setSelected (boolean (:atlas-rotate @state)))
                                       (.setOnAction (ui/event-handler event (swap! state assoc :atlas-rotate (.isSelected ^CheckBox (.getSource event))))))])
                               (row [(doto (identify! (CheckBox. (tr context-base "atlas-pma")) "atlas-pma")
                                       (.setSelected (boolean (:atlas-pma @state)))
                                       (.setOnAction (ui/event-handler event (swap! state assoc :atlas-pma (.isSelected ^CheckBox (.getSource event))))))
                                     (doto (identify! (CheckBox. (tr context-base "atlas-pot")) "atlas-pot")
                                       (.setSelected (boolean (:atlas-pot @state)))
                                       (.setOnAction (ui/event-handler event (swap! state assoc :atlas-pot (.isSelected ^CheckBox (.getSource event))))))])
                               (button context-base "export-preview" "export-preview"
                                       #(export-preview! (context) (.getText preview-path) (.getValue export-format) (:export-width @state 512) (:export-height @state 512)))])
        view-menu (doto (identify! (MenuButton. (tr context-base "view-settings")) "view-settings") (.setFocusTraversable false))
        reference-path (text-field "reference-image" (:reference-image @state "") #(swap! state assoc :reference-image %))
        view-tools (column [(doto (identify! (CheckBox. (tr context-base "workspace-peers")) "workspace-peers")
                              (.setSelected (boolean (:show-workspace-peers @state)))
                              (.setOnAction (ui/event-handler event (swap! state assoc :show-workspace-peers (.isSelected ^CheckBox (.getSource event))))))
                            (doto (identify! (CheckBox. (tr context-base "peer-sync")) "peer-sync")
                              (.setSelected (boolean (:sync-peer-animations @state)))
                              (.setOnAction (ui/event-handler event (swap! state assoc :sync-peer-animations (.isSelected ^CheckBox (.getSource event))))))
                            (row [(label (tr context-base "peer-animation"))
                                  (let [^TextField peer-field (doto (identify! (TextField. (str (or (:peer-animation-override @state) ""))) "peer-animation")
                                                                (.setPromptText (tr context-base "mixer-end-auto")))]
                                    (.addListener (.textProperty peer-field)
                                                  (reify ChangeListener (changed [_ _ _ v] (swap! state assoc :peer-animation-override (str v)))))
                                    peer-field)])
                            (row [(label (tr context-base "pinned-skins"))
                                  (let [^TextField pin-field (doto (identify! (TextField. (str (or (:pinned-skins @state) ""))) "pinned-skins")
                                                               (.setPromptText (tr context-base "pinned-skins-hint")))]
                                    (.addListener (.textProperty pin-field)
                                                  (reify ChangeListener (changed [_ _ _ v] (swap! state assoc :pinned-skins (str v)))))
                                    pin-field)])
                            (button context-base "live-preview-window" "live-preview-window" #(open-live-preview-window! (context)))
                            (doto (identify! (CheckBox. (tr context-base "ghosting")) "ghosting")
                              (.setSelected (boolean (:ghosting @state)))
                              (.setOnAction (ui/event-handler event (swap! state assoc :ghosting (.isSelected ^CheckBox (.getSource event))))))
                            (row [(label (tr context-base "ghost-before"))
                                  (number-field "ghost-before" (double (:ghost-before @state 1)) #(swap! state assoc :ghost-before (long (max 0 (min 10 %)))))
                                  (label (tr context-base "ghost-after"))
                                  (number-field "ghost-after" (double (:ghost-after @state 1)) #(swap! state assoc :ghost-after (long (max 0 (min 10 %)))))])
                            (row [(label (tr context-base "ghost-step"))
                                  (number-field "ghost-step" (double (:ghost-step @state 3.0)) #(swap! state assoc :ghost-step (max 1.0 (min 30.0 %))))
                                  (label (tr context-base "opacity"))
                                  (number-field "ghost-opacity" (double (:ghost-opacity @state 0.22)) #(swap! state assoc :ghost-opacity (max 0.02 (min 0.85 %))))])
                            (doto (identify! (CheckBox. (tr context-base "ghost-while-playing")) "ghost-while-playing")
                              (.setSelected (boolean (:ghost-while-playing @state)))
                              (.setOnAction (ui/event-handler event (swap! state assoc :ghost-while-playing (.isSelected ^CheckBox (.getSource event))))))
                            (doto (identify! (CheckBox. (tr context-base "ghost-selected-only")) "ghost-selected-only")
                              (.setSelected (boolean (:ghost-selected-only @state)))
                              (.setOnAction (ui/event-handler event (swap! state assoc :ghost-selected-only (.isSelected ^CheckBox (.getSource event))))))
                            (doto (identify! (CheckBox. (tr context-base "mute-audio")) "mute-audio")
                              (.setOnAction (ui/event-handler event ((:mute! (:audio (context))) (.isSelected ^CheckBox (.getSource event))))))
                            (label (tr context-base "reference-image")) reference-path
                            (button context-base "import-reference" "import-reference"
                                    (fn choose-reference []
                                      (when-let [file (dialogs/make-file-dialog (tr (context) "import-reference") [["Images" "*.png" "*.jpg" "*.jpeg" "*.gif" "*.bmp"]]
                                                                                (io/file (:project-root (context)) "reference.png") (.getWindow (.getScene root)))]
                                        (background-io! (context) #(project/import-reference! (:project-root (context)) file)
                                                        (fn reference-imported [path]
                                                          (swap! state assoc :reference-image path)
                                                          (.setText reference-path path)
                                                          (workspace/resource-sync! workspace))))))
                            (row [(label (tr context-base "opacity"))
                                  (number-field "reference-opacity" (:reference-opacity @state 0.35) #(swap! state assoc :reference-opacity (max 0.0 (min 1.0 %))))])
                            (button context-base "save-view" "save-view"
                                    #(change! (context) (fn [d] (assoc d :editor-view (select-keys @state [:zoom :pan-x :pan-y :reference-image :reference-opacity :ghosting :ghost-before :ghost-after :ghost-step :ghost-opacity :ghost-while-playing :ghost-selected-only :show-workspace-peers :sync-peer-animations :export-create-go-bones :atlas-trim :atlas-rotate :atlas-pma :atlas-pot :show-bones :show-images :show-names])))))])
        hierarchy-menu (doto (identify! (MenuButton. (tr context-base "new-menu")) "new-menu")
                         (.setFocusTraversable false))
        clip-menu (doto (identify! (MenuButton. (tr context-base "animation-settings")) "animation-settings")
                    (.setFocusTraversable false))
        details (doto (identify! (Label. (tr context-base "properties")) "details")
                  (.setMaxWidth Double/MAX_VALUE))
        details-pane (doto (identify! (column [details right]) "properties-pane")
                       (.setSpacing 0.0) (.setMinHeight 0.0))
        tools (mapv (fn [[id _glyph]]
                      (doto (identify! (ToggleButton. (tr context-base (str "tool-" id))) (str "tool-" id))
                        (.setGraphic (authoring-icon (keyword id)))
                        (.setTooltip (Tooltip. (str (tr context-base (str "tool-" id))
                                                    (when-let [key (get {"rotate" "C" "move" "V" "scale" "X" "shear" "Z"
                                                                         "weights" "G" "pose" "B" "create" "N"} id)]
                                                      (str " · " key)))))
                        (.setMaxWidth Double/MAX_VALUE)
                        (.setFocusTraversable false)
                        (.setOnAction (ui/event-handler _ (select-tool! (context) id)))))
                    [["rotate" "↻"] ["move" "✥"] ["scale" "⤢"] ["shear" "⌁"] ["mesh" "◇"] ["weights" "◉"] ["path" "∿"] ["pose" "✥"] ["create" "＋"]])
        palette-fields (into {} (map (fn [property]
                                       [property (doto (number-field (str "palette-" property) 0.0
                                                                     (fn [value]
                                                                       (pose-change! (context)
                                                                                     (fn [doc]
                                                                                       (if-let [frame (mesh-manipulator (context) doc)]
                                                                                         (change-mesh-value (context) doc frame property value)
                                                                                         (if-let [bone (selected-bone (context) doc)]
                                                                                           (change-displayed-value (context) doc bone property value)
                                                                                           doc))))))
                                                   (.setPrefWidth 64.0) (.setMinWidth 64.0) (.setMaxWidth Double/MAX_VALUE)
                                                   (.setAlignment Pos/CENTER_RIGHT))]))
                             ["rotation" "x" "y" "scale-x" "scale-y" "shear-x" "shear-y"])
        group-properties [["rotation"] ["x" "y"] ["scale-x" "scale-y"] ["shear-x" "shear-y"]]
        group-keys (mapv (fn [id properties]
                           (doto (identify! (Button.) (str "key-" id))
                             (.setFocusTraversable false)
                             (.setGraphic (authoring-icon :key))
                             (.setMinWidth 22.0) (.setPrefWidth 22.0) (.setMaxWidth 22.0)
                             (ui/add-style! "skeletal-key-button")
                             (.setTooltip (Tooltip. (str (tr context-base "key") " · " (coll/join-to-string ", " properties))))
                             (.setOnAction (ui/event-handler _ (key-properties! (context) properties)))))
                         ["rotation" "translation" "scale" "shear"] group-properties)
        transform-tools (doto (GridPane.) (.setHgap 2.0) (.setVgap 2.0))
        _ (doseq [[index properties] (coll/into-> group-properties [] (map-indexed vector))]
            (let [control ^ToggleButton (nth tools index)]
              (.setMinWidth control 76.0)
              (.setPrefWidth control 76.0)
              (.add transform-tools control 0 index)
              (if (= 1 (count properties))
                (.add transform-tools (get palette-fields (first properties)) 1 index 2 1)
                (doseq [[column property] (coll/into-> properties [] (map-indexed vector))]
                  (.add transform-tools (get palette-fields property) (inc column) index)))
              (.add transform-tools (nth group-keys index) 3 index)))
        space-buttons (mapv (fn [space]
                              (doto (identify! (ToggleButton. (tr context-base (str "space-" space))) (str "space-" space))
                                (.setGraphic (authoring-icon (keyword space)))
                                (.setMaxWidth Double/MAX_VALUE)
                                (.setFocusTraversable false)
                                (.setOnAction (ui/event-handler _ (swap! state assoc :coordinate-space space)))))
                            ["local" "parent" "world"])
        auto-key (doto (identify! (ToggleButton. (tr context-base "auto-key")) "auto-key")
                   (.setFocusTraversable false)
                   (.setSelected true)
                   (.setGraphic (authoring-icon :key))
                   (.setMaxWidth Double/MAX_VALUE)
                   (.setOnAction (ui/event-handler event
                                   (swap! state assoc :auto-key (.isSelected ^ToggleButton (.getSource event))))))
        compensation (mapv (fn [[id title]]
                             (doto (identify! (ToggleButton. title) id)
                               (.setGraphic (authoring-icon (if (= "compensate-bones" id) :bone :slot)))
                               (.setTooltip (Tooltip. (tr context-base (str id "-help"))))
                               (.setMaxWidth Double/MAX_VALUE)
                               (.setFocusTraversable false)
                               (.setOnAction (ui/event-handler event
                                               (swap! state assoc (keyword id) (.isSelected ^ToggleButton (.getSource event)))))))
                           [["compensate-bones" (tr context-base "compensate-bones")] ["compensate-images" (tr context-base "compensate-images")]])
        key-edited (button context-base "key-edited" "key-edited" #(key-edited! (context)))
        breadcrumb (doto (identify! (Label.) "selection-path") (.setMaxWidth javafx.scene.layout.Region/USE_PREF_SIZE))
        palette (doto (HBox. 4.0) (.setAlignment Pos/BOTTOM_CENTER))
        _ (.addAll (.getChildren palette) ^java.util.Collection
                   [(column [(nth tools 7) (nth tools 5) (nth tools 8)])
                    (column [(nth tools 4) (nth tools 6)])
                    transform-tools (column space-buttons) (column (conj compensation auto-key))])
        overlay (doto (identify! (column [breadcrumb palette]) "tool-palette")
                  (.setAlignment Pos/CENTER)
                  (.setMaxHeight javafx.scene.layout.Region/USE_PREF_SIZE))
        mode-toggle (doto (identify! (Button. (tr context-base "mode-setup")) "mode-toggle")
                      (.setFocusTraversable false)
                      (.setTooltip (Tooltip. (tr context-base "mode-toggle-tip")))
                      (.setOnAction (ui/event-handler _ (toggle-mode! (context)))))
        ghost-top-btn (doto (identify! (ToggleButton. (tr context-base "ghosting")) "top-ghost")
                        (.setFocusTraversable false)
                        (.setSelected (boolean (:ghosting @state)))
                        (.setTooltip (Tooltip. (str (tr context-base "ghosting") " · Ctrl+G")))
                        (ui/add-style! "skeletal-top-toggle")
                        (.setOnAction (ui/event-handler event
                                        (swap! state assoc :ghosting (.isSelected ^ToggleButton (.getSource event))))))
        import-top-btn (doto (identify! (Button. (tr context-base "top-import")) "top-import")
                         (.setFocusTraversable false)
                         (ui/add-style! "skeletal-top-btn")
                         (.setOnAction (ui/event-handler _
                                         (when-let [file (dialogs/make-file-dialog
                                                           (tr (context) "import")
                                                           [["Spine / DragonBones / PSD" "*.spine" "*.json" "*.spinejson" "*.skel" "*.dbbin" "*.dbproj" "*.psd" "*.psb"]
                                                            ["Spine project / JSON / Binary" "*.spine" "*.json" "*.spinejson" "*.skel"]
                                                            ["DragonBones Project / JSON / Binary" "*.dbproj" "*.json" "*.dbbin"]
                                                            ["Photoshop PSD / PSB" "*.psd" "*.psb"]]
                                                           (io/file (:project-root (context)) "skeleton.json")
                                                           (.getWindow (.getScene root)))]
                                           (import-file! (context) file)))))
        live-preview-top-btn (doto (identify! (Button. (tr context-base "live-preview-window")) "top-live-preview")
                               (.setFocusTraversable false)
                               (ui/add-style! "skeletal-top-btn")
                               (.setOnAction (ui/event-handler _ (open-live-preview-window! (context)))))
        fit-top-btn (doto (identify! (Button. (tr context-base "fit")) "top-fit")
                      (.setFocusTraversable false)
                      (.setTooltip (Tooltip. (str (tr context-base "fit") " · F")))
                      (ui/add-style! "skeletal-top-btn")
                      (.setOnAction (ui/event-handler _ (do (swap! state assoc :auto-fit true) (fit! (context))))))
        bottom (doto (identify! (column [timeline-tabs]) "animation-dock") (.setSpacing 0.0) (.setMinWidth 0.0))
        viewport-host (responsive-tool-host viewport overlay palette)
        right-split (doto (adaptive-split-pane
                            Orientation/VERTICAL
                            (fn fit-right-panes [^SplitPane split]
                              (let [height (.getHeight split)]
                                (when (pos? height)
                                  (let [scale (min 1.0 (/ (max 0.0 (- height 12.0)) 300.0))]
                                    (set-min-height! left (* 120.0 scale))
                                    (set-min-height! details-pane (* 140.0 scale)))))))
                      (identify! "right-split"))
        center (adaptive-split-pane
                 Orientation/HORIZONTAL
                 (fn fit-center-panes [^SplitPane split]
                   (let [width (.getWidth split)
                         height (.getHeight split)]
                     (when (pos? width)
                       (let [scale (min 1.0 (/ (max 0.0 (- width 12.0)) 460.0))]
                         (set-min-width! viewport-host (* 160.0 scale))
                         (set-min-width! right-split (* 240.0 scale))))
                     (when (pos? height)
                       (set-min-height! viewport-host (min 100.0 height))))))
        layout-split (doto (adaptive-split-pane
                             Orientation/VERTICAL
                             (fn fit-layout-panes [^SplitPane split]
                               (let [height (.getHeight split)]
                                 (when (pos? height)
                                   (if-not (= 2 (.size (.getItems split)))
                                     (set-min-height! center (min 200.0 height))
                                     (let [scale (min 1.0 (/ (max 0.0 (- height 12.0)) 380.0))]
                                       (set-min-height! center (* 200.0 scale))
                                       (set-min-height! bottom (* 180.0 scale))
                                       (set-min-height! timeline-tabs (* 140.0 scale))))))))
                       (identify! "layout-split"))
        view-node (first (g/tx-nodes-added (g/transact {:undoable false} (g/make-node SkeletalAnimationView))))]
    (add-watch state ::cursor
               (fn [_ state before after]
                 (when (not= (tools/cursor before) (tools/cursor after))
                   (swap! state (fn [current]
                                  (cond-> (dissoc current :pending-pose :draft :pose-undo :pose-redo)
                                    (and (= (:animation before) (:animation after))
                                         (= "animate" (:mode after))
                                         (:pending-pose before)
                                         (zero? (count (:pose-redo before))))
                                    (assoc :discarded-pose (:pending-pose before))))))))
    (.addEventFilter root javafx.scene.input.KeyEvent/KEY_PRESSED
      (ui/event-handler event
        (let [redo (.isShiftDown ^javafx.scene.input.KeyEvent event)
              history (get @state (if redo :pose-redo :pose-undo))]
          (when (and (= KeyCode/Z (.getCode ^javafx.scene.input.KeyEvent event))
                     (.isShortcutDown ^javafx.scene.input.KeyEvent event)
                     (not (instance? javafx.scene.control.TextInputControl (.getTarget ^javafx.scene.input.KeyEvent event)))
                     (or (pos? (count history)) (and (not redo) (:discarded-pose @state))))
            (if (pos? (count history))
              (swap! state tools/undo-pose redo)
              (swap! state tools/restore-discarded))
            (.consume ^javafx.scene.input.KeyEvent event)))))
    (let [items (vec (.getItems ^ToolBar batch-tools))]
      (.clear (.getItems ^ToolBar batch-tools))
      (.addAll (.getItems ^ToolBar clip-tools) ^java.util.Collection items))
    (let [transport (mapv (fn [[id command]]
                            (button context-base id id #(transport! (context) command)))
                          [["previous-key" :previous-key] ["previous-frame" :previous-frame]
                           ["next-frame" :next-frame] ["next-key" :next-key]])]
      (.addAll (.getItems ^ToolBar playback) 2 ^java.util.Collection transport))
    ;; Spine-style compact top bar: direct Mode, Skeleton, Animation, Skin, Import, Project, Tools, Ghost, Preview, View, Texture, Fit.
    (let [file-controls (vec (.getItems ^ToolBar toolbar))]
      (.clear (.getItems ^ToolBar toolbar))
      (.add (.getItems file-menu) (settings-menu-item (column (into (subvec file-controls 5) [workspace-tools preview-tools])) 400.0)))
    (doseq [[^MenuButton menu title] [[file-menu (tr context-base "project-menu")]
                                      [hierarchy-menu (tr context-base "top-tools")]
                                      [view-menu (tr context-base "view-settings")]
                                      [texture-menu (tr context-base "texture-output")]]]
      (.setText menu title)
      (.setTooltip menu (Tooltip. title))
      (.setAccessibleText menu title)
      (ui/add-style! menu "skeletal-top-menu")
      (.setOnShowing menu
                     (ui/event-handler _
                       (when (identical? menu texture-menu) ((:refresh! texture-tools)))
                       (doseq [^MenuItem item (.getItems menu)
                               :when (instance? CustomMenuItem item)
                               :let [content (.getContent ^CustomMenuItem item)]
                               :when (instance? ScrollPane content)]
                         (.setPrefViewportHeight ^ScrollPane content (min 420.0 (max 180.0 (- (.getHeight (.getScene root)) 110.0))))))))
    (.add (.getItems view-menu) (settings-menu-item view-tools 400.0))
    (ui/user-data! root ::setup-controls (into [hierarchy-tools constraint-tools] (:setup-controls hierarchy)))
    (let [add-tool-item! (fn [title-key action]
                           (.add (.getItems hierarchy-menu)
                                 (doto (MenuItem. (tr context-base title-key))
                                   (.setOnAction (ui/event-handler _ (action))))))]
      (add-tool-item! "find-replace" #(open-find-replace-dialog! (context)))
      (add-tool-item! "rig-health-check" #(open-rig-health-dialog! (context)))
      (add-tool-item! "nested-attachments" #(open-nested-attachments-dialog! (context)))
      (.add (.getItems hierarchy-menu) (SeparatorMenuItem.))
      (add-tool-item! "retarget-animation" #(open-retarget-dialog! (context)))
      (add-tool-item! "pose-library" #(open-pose-library-dialog! (context)))
      (add-tool-item! "bone-mask-split" #(open-bone-mask-split-dialog! (context)))
      (.add (.getItems hierarchy-menu) (SeparatorMenuItem.))
      (add-tool-item! "clean-up-keys"
                      #(let [removed (atom 0)]
                         (change! (context)
                                  (fn [d]
                                    (let [res (timeline/clean-up-keys d (:animation @state))]
                                      (reset! removed (:removed-count res))
                                      (:document res))))
                         (message! (context) (str (tr (context) "clean-up-keys") ": -" @removed))))
      (add-tool-item! "bake-to-keys"
                      #(let [info (atom nil)]
                         (change! (context)
                                  (fn [d]
                                    (let [res (timeline/bake-animation-to-keys d (:animation @state) 30.0)]
                                      (reset! info res)
                                      (:document res))))
                         (when-let [{:keys [frames bones-baked]} @info]
                           (message! (context) (str (tr (context) "bake-to-keys") ": " frames "f · " bones-baked " bones"))))))
    (.setTooltip workspace-choice (Tooltip. (tr context-base "skeletons")))
    (.setTooltip animation-choice (Tooltip. (tr context-base "animations")))
    (.setTooltip skin-choice (Tooltip. (tr context-base "skins")))
    (.setPrefWidth workspace-choice 105.0) (.setMinWidth workspace-choice 70.0)
    (.setPrefWidth animation-choice 120.0) (.setMinWidth animation-choice 80.0)
    (.setPrefWidth skin-choice 105.0) (.setMinWidth skin-choice 70.0)
    (let [top-spacer (doto (Region.) (HBox/setHgrow Priority/ALWAYS))
          top-bar (doto (identify! (HBox. 5.0) "top-bar")
                    (.setAlignment Pos/CENTER_LEFT))]
      (.addAll (.getChildren top-bar) ^java.util.Collection
               [mode-toggle
                (Separator. Orientation/VERTICAL)
                workspace-choice animation-choice skin-choice
                (Separator. Orientation/VERTICAL)
                import-top-btn file-menu hierarchy-menu
                (Separator. Orientation/VERTICAL)
                ghost-top-btn live-preview-top-btn view-menu texture-menu
                top-spacer fit-top-btn])
      (.setTop root top-bar)
      (when-let [css (io/resource "skeletal-animation-inspector.css")]
        (.add (.getStylesheets root) (str css))))
    ;; Put tool controls over the bottom of the canvas, matching the reference workspace.
    (.addAll (.getChildren palette) ^java.util.Collection
             [(column [(doto (identify! (CheckBox. (tr context-base "bone")) "show-bones")
                         (.setSelected true)
                         (.setOnAction (ui/event-handler event (swap! state assoc :show-bones (.isSelected ^CheckBox (.getSource event))))))
                       (doto (identify! (CheckBox. (tr context-base "images")) "show-images")
                         (.setSelected true)
                         (.setOnAction (ui/event-handler event (swap! state assoc :show-images (.isSelected ^CheckBox (.getSource event))))))
                       (doto (identify! (CheckBox. (tr context-base "names")) "show-names")
                         (.setOnAction (ui/event-handler event (swap! state assoc :show-names (.isSelected ^CheckBox (.getSource event))))))])])
    (StackPane/setAlignment overlay Pos/BOTTOM_CENTER)
    (StackPane/setMargin overlay (Insets. 0.0 8.0 8.0 8.0))
    (.setPickOnBounds viewport false)
    (add-watch state ::selection-history
               (fn [_ _ before after]
                 (let [fields [:selected-kind :selected :selected-bones :selected-slots :selected-attachment :tree-selection]
                       old (select-keys before fields) selected (select-keys after fields)]
                   (when (not= old selected)
                     (if (:selection-replay after)
                       (swap! state dissoc :selection-replay)
                       (swap! state (fn [current]
                                      (let [history (:selection-history current [old])
                                            index (:selection-index current (dec (count history)))
                                            history (conj (subvec (vec history) 0 (inc index)) selected)]
                                        (assoc current :selection-history history :selection-index (dec (count history)))))))))))
    (reset! context-ref (assoc context-base :export-compatibility-label export-status :current-frame current-frame :timeline-scroll timeline-scroll :layout-split layout-split :animation-dock bottom :inspector-scroll right :selection-path breadcrumb :tool-buttons tools :space-buttons space-buttons :group-keys (mapv vector group-keys group-properties) :auto-key-button auto-key :key-edited-button key-edited :palette-fields palette-fields :mix-overlay-choice mix-overlay-choice :workspace-choice workspace-choice :workspace-name workspace-name :mix-enabled-control nil :animation-choice animation-choice :skin-choice skin-choice :duration-field duration-field :play-button play-button :mode-choice mode-choice :mode-button mode-toggle :ghost-top-button ghost-top-btn :tool-choice tool-choice :property-choice property-choice :interpolation-choice interpolation-choice :clip-name-field clip-name-field :refresh-curve (:refresh! curve) :curve curve))
    (doseq [[property field] palette-fields]
      (install-palette-number-preview! (context) field property))
    (doseq [property ["scale-x" "scale-y"]
            :let [field ^TextField (get palette-fields property)]]
      (.setOnMousePressed field
                          (ui/event-handler _
                            (when (and (= "world" (:coordinate-space @state)) (not (mesh-manipulator (context) (document (context)))))
                              (let [doc (document (context))
                                    bone (selected-bone (context) doc)
                                    sampled (entity (pose (context) doc) (:id bone))]
                                (swap! state assoc :editing-local-scale true)
                                (refresh-number-field! field (get sampled (keyword property) 1.0))))))
      (.addListener (.focusedProperty field)
                    (reify ChangeListener
                      (changed [_ _ _ focused]
                        (swap! state assoc :editing-local-scale focused)
                        (when (and focused (= "world" (:coordinate-space @state)) (not (mesh-manipulator (context) (document (context)))))
                          (let [doc (document (context))
                                bone (selected-bone (context) doc)
                                sampled (entity (pose (context) doc) (:id bone))]
                            (refresh-number-field! field (get sampled (keyword property) 1.0))))))))
    (.setPrefWidth import-path 180.0) (.setPromptText import-path (tr context-base "import-path"))
    (.setPrefWidth export-path 150.0)
    (.setMinWidth skin-choice 60.0) (.setPrefWidth skin-choice 110.0)
    (HBox/setHgrow skin-choice Priority/ALWAYS)
    (.setPrefWidth left 260.0) (.setMinWidth left 180.0)
    (.setMinWidth side 210.0) (.setPrefWidth side 260.0)
    (.setMinWidth details-pane 260.0) (.setPrefWidth details-pane 330.0)
    (VBox/setVgrow right Priority/ALWAYS)
    (VBox/setVgrow tree Priority/ALWAYS)
    (.setShowRoot tree true)
    (.setSelectionMode (.getSelectionModel tree) SelectionMode/MULTIPLE)
    (install-tree-cells! (context))
    (.addListener (.selectedItemProperty (.getSelectionModel tree))
                  (reify ChangeListener
                    (changed [_ _ _ item]
                      (when (and item (not (:refreshing @state)))
                        (let [{:keys [kind id] :as entry} (.getValue ^TreeItem item)]
                          (case kind
                            :attachment (select-tree-attachment! (context) entry)
                            :animation (swap! state assoc :animation id :time 0.0 :preview-time 0.0 :mix-transition nil :mixer-enabled false :mixer-state nil :mixer-sample nil :playing false :selected-key nil :selected-keys #{})
                            :skin (do (change! (context) #(data/select-skin % id))
                                      (swap! state assoc :rigging-panel :skins :inspector-token nil))
                            (:bone :slot :ik :transform :path :physics :event) (set-selection! (context) kind id)
                            (set-selection! (context) nil nil))
                          (when (contains? #{:bone :slot :attachment} kind)
                            (sync-tree-selection! (context) (mapv #(.getValue ^TreeItem %) (.getSelectedItems (.getSelectionModel tree))))))))))
    (.addListener (.getSelectedItems (.getSelectionModel tree))
                  (reify ListChangeListener
                    (onChanged [_ _]
                      (when-not (:refreshing @state)
                        (ui/run-later
                          (let [items (mapv #(.getValue ^TreeItem %) (.getSelectedItems (.getSelectionModel tree)))]
                            (if (zero? (count items))
                              (set-selection! (context) nil nil)
                              (when (contains? #{:slot :bone :attachment} (:selected-kind @state))
                                (sync-tree-selection! (context) items)))))))))
    (.addAll (.getChildren viewport) ^java.util.Collection [background (:node renderer) canvas overlay])
    (.setManaged background false)
    (.setManaged canvas false)
    (.setManaged ^Node (:node renderer) false)
    (.setMinSize viewport 0.0 0.0)
    (.setMinHeight right 0.0)
    (.setMinHeight left 0.0)
    (.addAll (.getItems right-split) ^java.util.Collection [left details-pane])
    (.setDividerPositions right-split (double-array [0.48]))
    (.addAll (.getItems center) ^java.util.Collection [viewport-host right-split])
    (.setDividerPositions center (double-array [0.74]))
    ;; The resource dock menu overlays the bottom-right corner of the editor.
    ;; Reserve only footer space so it cannot intercept the toolbar overflow.
    (.setPadding bottom (Insets. 0.0 20.0 0.0 0.0))
    (.setBottom root status)
    (.setMinHeight center 200.0)
    (.setMinHeight bottom 180.0)
    (.add (.getItems layout-split) center)
    (.setCenter root layout-split)
    (doseq [group (.getChildren palette)]
      (ui/add-style! group "skeletal-tool-group")
      (when (instance? VBox group)
        (.setSpacing ^VBox group 2.0)
        (.setMaxHeight ^VBox group javafx.scene.layout.Region/USE_PREF_SIZE)))
    (.setConverter mode-choice
                   (proxy [StringConverter] []
                     (toString [value] (tr context-base (str "mode-" value)))
                     (fromString [value] value)))
    (let [timeline-content (doto (column [playback timeline-scroll]) (.setSpacing 0.0))
          curve-content (doto (column [(:node curve)]) (.setSpacing 0.0))
          mixer-body (doto (column [clip-tools
                                    (row [key-edited
                                          (button context-base "key-shown" "key-shown"
                                                  #(key-properties! (context) (mapv :property (timeline-tracks (context) (document (context))))))])
                                    repeat-tools
                                    (row [mix-tools mixer-tools])])
                       (.setPadding (Insets. 6.0)))
          mixer-scroll (doto (ScrollPane. mixer-body)
                         (.setFocusTraversable false)
                         (.setFitToWidth true))
          mixer-dock-content (doto (column [mixer-scroll]) (.setSpacing 0.0))]
      (.setContent ^Tab (.get (.getTabs timeline-tabs) 0) timeline-content)
      (.setContent ^Tab (.get (.getTabs timeline-tabs) 1) curve-content)
      (.setContent ^Tab (.get (.getTabs timeline-tabs) 2) mixer-dock-content)
      (.setContent ^Tab (.get (.getTabs timeline-tabs) 3) event-content)
      (VBox/setVgrow timeline-scroll Priority/ALWAYS)
      (VBox/setVgrow (:node curve) Priority/ALWAYS)
      (VBox/setVgrow mixer-scroll Priority/ALWAYS)
      (VBox/setVgrow event-log Priority/ALWAYS)
      (.addListener (.selectedIndexProperty (.getSelectionModel timeline-tabs))
                    (reify ChangeListener
                      (changed [_ _ _ index]
                        (let [idx (int index)]
                          (.remove (.getChildren timeline-content) playback)
                          (.remove (.getChildren ^VBox (:transport-host curve)) playback)
                          (.remove (.getChildren mixer-dock-content) playback)
                          (.remove (.getChildren event-content) playback)
                          (.add (.getChildren ^VBox (nth [timeline-content (:transport-host curve) mixer-dock-content event-content] idx))
                                (if (= 1 idx) 1 0) playback))))))
    (.setConverter property-choice
                   (proxy [StringConverter] []
                     (toString [value]
                       (if-let [track (coll/first-where #(= value (navigation/channel-id %))
                                                        (timeline-tracks (context) (document (context))))]
                         (track-title (context) track) (str value)))
                     (fromString [value] value)))
    (install-transport-shortcuts! (context))
    (install-global-shortcuts! (context))
    (install-animation-toolbar! (context) playback (first (.getChildren ^VBox (:transport-host curve))))
    ;; Switch through curves tab once so the shared transport is parented cleanly, then land on Timeline (Dopesheet).
    (.select (.getSelectionModel timeline-tabs) 1)
    (.select (.getSelectionModel timeline-tabs) 0)
    (VBox/setVgrow timeline-tabs Priority/ALWAYS)
    (.setMinHeight timeline-tabs 140.0)
    (.setManaged timeline false)
    (.setWrapText status true)
    (.bind (.visibleProperty status) (.isNotEmpty (.textProperty status)))
    (.bind (.managedProperty status) (.visibleProperty status))
    (AnchorPane/setTopAnchor root 0.0) (AnchorPane/setRightAnchor root 0.0)
    (AnchorPane/setBottomAnchor root 0.0) (AnchorPane/setLeftAnchor root 0.0)
    (.add (.getChildren parent) root)
    (canvas-events! (context)) (timeline-events! (context))
    (let [dispose (ui/node-timer! root nil "skeletal-animation-editor" #(refresh! (context) %))]
      (ui/on-closed! tab (fn [_] (remove-watch state ::selection-history) (remove-watch state ::cursor) (dispose) ((:dispose! (:audio (context)))) (reset! (:images (context)) {}) (.remove (.getChildren parent) root))))
    (ui/user-data! root ::context (context))
    (swap! state assoc :view-node view-node :bound-resource-node resource-node)
    (install-resource-guard! (context))
    view-node))

(defn register-view-types [workspace]
  (workspace/register-view-type workspace
    :id :skeletal-animation
    :label (localization/message "resource.view.skeletal-animation")
    :make-view-fn #'make-view))
