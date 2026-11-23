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

(ns editor.gui-layout
  "Visual Rect Tool editing for GUI and scene resources."
  (:require [dynamo.graph :as g]
            [editor.camera :as camera]
            [editor.fxui :as fxui]
            [editor.geom :as geom]
            [editor.gui-rect :as gui-rect]
            [editor.localization :as localization]
            [editor.pose :as pose]
            [editor.properties :as properties]
            [editor.scene-tools :as scene-tools]
            [editor.ui :as ui]
            [util.coll :as coll])
  (:import [editor.types AABB]
           [javafx.beans.value ChangeListener]
           [javafx.event Event]
           [javafx.scene Node Parent]
           [javafx.scene.canvas Canvas GraphicsContext]
           [javafx.scene.control Control Tab]
           [javafx.scene.input KeyCode KeyEvent MouseButton MouseEvent]
           [javafx.scene.layout Pane]
           [javafx.scene.paint Color]
           [javafx.stage Window]
           [javax.vecmath Matrix4d Point3d Quat4d Vector3d]))

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

(def pivot-points
  {:pivot-nw [0.0 1.0] :pivot-n [0.5 1.0] :pivot-ne [1.0 1.0]
   :pivot-w [0.0 0.5] :pivot-center [0.5 0.5] :pivot-e [1.0 0.5]
   :pivot-sw [0.0 0.0] :pivot-s [0.5 0.0] :pivot-se [1.0 0.0]})

(def ^:private snap-pivot-coords
  (vec (vals pivot-points)))

(defn rect-corners-for-pivot [[px py] [width height]]
  (let [left (- (* (double px) (double width)))
        bottom (- (* (double py) (double height)))
        right (+ left (double width))
        top (+ bottom (double height))]
    [[left bottom] [right bottom] [right top] [left top]]))

(defn rect-corners [pivot size]
  (rect-corners-for-pivot (pivot-points pivot) size))

(defn local-delta->parent [rotation scale delta]
  (let [[x y z w] rotation
        matrix (doto (Matrix4d.) (.setIdentity) (.setRotation (Quat4d. (double x) (double y) (double z) (double w))))
        [dx dy dz] (mapv (fn [s d] (* (double s) (double d))) scale delta)
        vector (Vector3d. (double dx) (double dy) (double dz))]
    (.transform matrix vector)
    [(.x vector) (.y vector) (.z vector)]))

(defn pivot-delta [size old-pivot new-pivot]
  (conj (mapv (fn [size old new] (* (double size) (- (double new) (double old))))
              size (pivot-points old-pivot) (pivot-points new-pivot))
        0.0))

(defn- resize-axis-length [length handle delta pivot around-pivot]
  (let [length (double length)
        handle (double handle)
        delta (double delta)
        pivot (double pivot)]
    (if (zero? handle)
      length
      (let [denom (if (pos? handle) (- 1.0 pivot) pivot)]
        (if (and around-pivot (> denom 1.0e-6))
          (max 1.0 (+ length (/ (* handle delta) denom)))
          (max 1.0 (+ length (* handle delta))))))))

(defn- resize-axis-min [length next-length handle geom-pivot tool-pivot around-pivot]
  (let [length (double length)
        next-length (double next-length)
        handle (double handle)
        geom-pivot (double geom-pivot)
        tool-pivot (double tool-pivot)]
    (if (zero? handle)
      (- (* geom-pivot length))
      (let [denom (if (pos? handle) (- 1.0 tool-pivot) tool-pivot)]
        (if (and around-pivot (> denom 1.0e-6))
          (- (* (- tool-pivot geom-pivot) length) (* tool-pivot next-length))
          (if (neg? handle)
            (- (* (- 1.0 geom-pivot) length) next-length)
            (- (* geom-pivot length))))))))

(defn resize-rect-geometry
  "Resize in the original local plane. Keeps the opposite edge fixed by default,
  or keeps tool-pivot fixed when around-pivot is true. Returns the new size and
  the displacement of the node's local origin in that plane."
  [[gx gy] [px py] size [hx hy] [dx dy] proportional around-pivot]
  (let [[width height depth] size
        width (double width)
        height (double height)
        gx (double gx)
        gy (double gy)
        px (double px)
        py (double py)
        hx (double hx)
        hy (double hy)
        dx (double dx)
        dy (double dy)
        raw-width (double (resize-axis-length width hx dx px around-pivot))
        raw-height (double (resize-axis-length height hy dy py around-pivot))
        [next-width next-height]
        (if (and proportional (not (zero? hx)) (not (zero? hy)) (pos? width) (pos? height))
          (let [ratio (max (/ raw-width width) (/ raw-height height))]
            [(max 1.0 (* width ratio)) (max 1.0 (* height ratio))])
          [raw-width raw-height])
        next-width (double next-width)
        next-height (double next-height)
        min-x (double (resize-axis-min width next-width hx gx px around-pivot))
        min-y (double (resize-axis-min height next-height hy gy py around-pivot))]
    {:size [next-width next-height depth]
     :delta [(+ min-x (* gx next-width))
             (+ min-y (* gy next-height))
             0.0]}))

(defn resize-rect
  "Resize in the original local plane, keeping the opposite edge fixed.
  Returns the new size and the displacement of the pivot in that plane."
  [pivot size handle delta proportional]
  (let [coords (pivot-points pivot)]
    (resize-rect-geometry coords coords size handle delta proportional false)))

(defn rotate-rect-around-pivot
  "Rotate around tool-pivot in the local XY plane by angle-rad.
  Returns the new quaternion rotation and the parent-space position delta
  that keeps tool-pivot stationary."
  [[gx gy] [px py] [width height] rotation scale angle-rad]
  (let [half (* 0.5 (double angle-rad))
        [rx ry rz rw] rotation
        next-quat (doto (Quat4d. (double rx) (double ry) (double rz) (double rw))
                    (.mul (Quat4d. 0.0 0.0 (Math/sin half) (Math/cos half)))
                    (.normalize))
        next-rotation [(.x next-quat) (.y next-quat) (.z next-quat) (.w next-quat)]
        pivot-local [(* (- (double px) (double gx)) (double width))
                     (* (- (double py) (double gy)) (double height))
                     0.0]
        before (local-delta->parent rotation scale pivot-local)
        after (local-delta->parent next-rotation scale pivot-local)]
    {:rotation next-rotation
     :delta (mapv - before after)}))

(defn- resolve-property-entry [evaluation-context node-id property]
  (let [entry (get-in (g/node-value node-id :_properties evaluation-context) [:properties property])]
    (assert entry (str "Missing property: " property))
    (assoc entry
      :key property
      :node-id (or (:node-id entry) node-id)
      :prop-kw (or (:prop-kw entry) property))))

(defn property-steps [evaluation-context node-id property value]
  (let [entry (resolve-property-entry evaluation-context node-id property)]
    (properties/set-value evaluation-context entry value)))

(defn commit! [changes label]
  (let [evaluation-context (g/make-evaluation-context)
        resolved (into []
                       (keep (fn [[node-id property value]]
                               (let [entry (resolve-property-entry evaluation-context node-id property)
                                     target-node (:node-id entry)
                                     target-prop (:prop-kw entry)]
                                 (when-not (= value (g/node-value target-node target-prop evaluation-context))
                                   [entry target-node target-prop value]))))
                       changes)]
    (when (coll/not-empty resolved)
      (g/transact
        {:tx-data-context-map {:edited-endpoints (into #{} (map (fn [[_ target-node target-prop _]]
                                                                  (g/endpoint target-node target-prop)))
                                                       resolved)}}
        (into (vec (g/operation-label label))
              (mapcat (fn [[entry _ _ value]]
                        (properties/set-value evaluation-context entry value)))
              resolved)))))

(defn- child-compensation [node-id delta evaluation-context]
  (into []
        (keep (fn [child]
                (let [id (:node-id child)]
                  (when-not (and (g/has-property? (g/node-type* id) :rect-transform)
                                 (g/node-value id :rect-transform evaluation-context))
                    [id :position (mapv - (g/node-value id :position evaluation-context) delta)]))))
        (g/node-value node-id :scene-children evaluation-context)))

(defn- node-size [node-id entries evaluation-context]
  (g/node-value node-id (if (contains? entries :rect-transform) :rect-size :manual-size) evaluation-context))

(defn pivot-changes [node-id pivot keep-appearance evaluation-context]
  (let [entries (:properties (g/node-value node-id :_properties evaluation-context))
        size (node-size node-id entries evaluation-context)
        rect-enabled (g/node-value node-id :rect-transform evaluation-context)
        position (g/node-value node-id :rect-position evaluation-context)
        delta (pivot-delta size (g/node-value node-id :pivot evaluation-context) pivot)]
    (cond-> [[node-id :pivot pivot]]
      rect-enabled
      (into [[node-id :rect-reference (g/node-value node-id :rect-parent evaluation-context)]
             [node-id :manual-size size] [node-id :position position]])
      keep-appearance
      (into (into [[node-id :position
                    (mapv + position (local-delta->parent (g/node-value node-id :rotation evaluation-context)
                                                          (g/node-value node-id :scale evaluation-context) delta))]]
                  (child-compensation node-id delta evaluation-context))))))

(defn- message [localization-state suffix]
  (localization-state (localization/message (str "gui-layout." suffix))))

(defn- animation-preview-active? [app-view]
  (boolean
    (when-let [view (g/node-value app-view :active-view)]
      (when (g/has-property? (g/node-type* view) :animation-preview-active)
        (g/node-value view :animation-preview-active)))))

(def inspector-properties
  #{:id :enabled :visible :position :rotation :scale :manual-size :texture-size
    :size-mode :pivot :x-anchor :y-anchor})

(defn- preset-graphic [pivot]
  (let [[x y] (pivot-points pivot)]
    {:fx/type :pane
     :min-width 26.0 :pref-width 26.0 :max-width 26.0
     :min-height 22.0 :pref-height 22.0 :max-height 22.0
     :mouse-transparent true
     :children [{:fx/type :rectangle :x 4.0 :y 4.0 :width 18.0 :height 14.0
                 :style "-fx-fill: transparent; -fx-stroke: -df-text-dark;"}
                {:fx/type :circle :center-x (+ 4.0 (* 18.0 (double x)))
                 :center-y (+ 4.0 (* 14.0 (- 1.0 (double y)))) :radius 2.5
                 :style "-fx-fill: -df-defold-blue-lighter;"}]}))

(defn rect-preset-changes [node-id preset set-pivot set-position evaluation-context]
  (let [parent (g/node-value node-id :rect-parent evaluation-context)
        old-pivot (g/node-value node-id :pivot evaluation-context)
        pivot (if set-pivot
                (first (coll/first-where #(= (:pivot preset) (val %)) pivot-points))
                old-pivot)
        size (g/node-value node-id :rect-size evaluation-context)
        position (g/node-value node-id :rect-position evaluation-context)
        delta (pivot-delta size old-pivot pivot)
        position (mapv + position (local-delta->parent (g/node-value node-id :rotation evaluation-context)
                                                       (g/node-value node-id :scale evaluation-context) delta))
        {:keys [anchor-min anchor-max]} preset
        [position size]
        (if set-position
          (reduce (fn [[position size] axis]
                    (let [span (- (double (anchor-max axis)) (double (anchor-min axis)))
                          length (if (pos? span) (* span (double (parent axis))) (double (size axis)))
                          anchor (+ (double (anchor-min axis)) (* span (double ((pivot-points pivot) axis))))]
                      [(assoc position axis (* (- anchor (double (parent (+ (long axis) 2)))) (double (parent axis))))
                       (assoc size axis length)]))
                  [position size] [0 1])
          [position size])
        entries (:properties (g/node-value node-id :_properties evaluation-context))]
    (cond-> (into [[node-id :rect-transform true]
                   [node-id :rect-anchor-min anchor-min] [node-id :rect-anchor-max anchor-max]
                   [node-id :rect-reference parent] [node-id :position position]
                   [node-id :manual-size size] [node-id :pivot pivot]]
                  (child-compensation node-id delta evaluation-context))
      (contains? entries :size-mode) (conj [node-id :size-mode :size-mode-manual]))))

(defn- rect-preset-graphic [anchor-min anchor-max]
  {:fx/type :pane
   :min-width 30.0 :pref-width 30.0 :max-width 30.0
   :min-height 25.0 :pref-height 25.0 :max-height 25.0
   :mouse-transparent true
   :children
   (into [{:fx/type :rectangle :x 4.0 :y 4.0 :width 22.0 :height 17.0
           :style "-fx-fill: transparent; -fx-stroke: -df-text-dark;"}
          {:fx/type :rectangle
           :x (+ 4.0 (* 22.0 (double (first anchor-min))))
           :y (+ 4.0 (* 17.0 (- 1.0 (double (second anchor-max)))))
           :width (* 22.0 (- (double (first anchor-max)) (double (first anchor-min))))
           :height (* 17.0 (- (double (second anchor-max)) (double (second anchor-min))))
           :style "-fx-fill: transparent; -fx-stroke: -df-defold-blue-lighter;"}]
         (map (fn [[x y]]
                {:fx/type :circle :center-x (+ 4.0 (* 22.0 (double x)))
                 :center-y (+ 4.0 (* 17.0 (- 1.0 (double y)))) :radius 2.0
                 :style "-fx-fill: -df-defold-blue-lighter;"}))
         (into [] (distinct) [[(first anchor-min) (second anchor-min)] [(first anchor-min) (second anchor-max)]
                              [(first anchor-max) (second anchor-min)] [(first anchor-max) (second anchor-max)]]))})

(defn- rect-preset-popup [node-id app-view localization-state render-grid]
  (let [enabled (g/node-value node-id :rect-transform)
        anchor-min (g/node-value node-id :rect-anchor-min)
        anchor-max (g/node-value node-id :rect-anchor-max)
        apply-preset! (fn [^Node source preset set-pivot set-position]
                        (when-not (ui/user-data source ::preset-applied)
                          (ui/user-data! source ::preset-applied true)
                          (when-not (animation-preview-active? app-view)
                            (commit! (rect-preset-changes node-id preset set-pivot set-position (g/make-evaluation-context))
                                     (localization/message "gui-layout.operation")))
                          (.hide (.getWindow (.getScene source)))))]
    {:fx/type :custom-menu-item :hide-on-click false
     :style-class ["menu-item" "custom-menu-item" "gui-layout-preset-popup"]
     :content
     {:fx/type fxui/vertical :spacing :small :padding :small
      :children
      (into [] (remove nil?)
            [{:fx/type fxui/label :text (message localization-state "anchor-presets")}
             {:fx/type fxui/label :color :hint :text (message localization-state "preset-modifiers")}
             {:fx/type fxui/grid :spacing :small
              :children
              (into
                (into
                  (mapv (fn [column label]
                          {:fx/type fxui/label :text (message localization-state label)
                           :grid-pane/column (inc (long column)) :grid-pane/row 0})
                        (range 4) ["left" "center" "right" "stretch"])
                  (map-indexed (fn [row label]
                                 {:fx/type fxui/label :text (message localization-state label)
                                  :grid-pane/column 0 :grid-pane/row (inc (long row))}))
                  ["top" "middle" "bottom" "stretch"])
                (map (fn [{:keys [column row] :as preset}]
                       {:fx/type fxui/toggle-button
                        :id (str "gui-rect-preset-" column "-" row)
                        :style-class "gui-rect-preset-cell"
                        :graphic (rect-preset-graphic (:anchor-min preset) (:anchor-max preset))
                        :selected (and enabled (= anchor-min (:anchor-min preset)) (= anchor-max (:anchor-max preset)))
                        :grid-pane/column (inc (long column)) :grid-pane/row (inc (long row))
                        :tooltip (str (message localization-state (nth ["left" "center" "right" "stretch"] column))
                                      " / " (message localization-state (nth ["top" "middle" "bottom" "stretch"] row)))
                        :on-mouse-pressed (fn [^MouseEvent event]
                                            (ui/user-data! (.getSource event) ::preset-applied false)
                                            (ui/user-data! (.getSource event) ::preset-modifiers [(.isShiftDown event) (.isAltDown event)]))
                        :on-key-pressed (fn [^KeyEvent event]
                                          (ui/user-data! (.getSource event) ::preset-applied false)
                                          (ui/user-data! (.getSource event) ::preset-modifiers [(.isShiftDown event) (.isAltDown event)]))
                        ;; JavaFX button behavior ignores modified mouse presses.
                        :on-mouse-clicked (fn [^MouseEvent event]
                                            (when (and (= MouseButton/PRIMARY (.getButton event))
                                                       (or (.isShiftDown event) (.isAltDown event)))
                                              (apply-preset! (.getSource event) preset (.isShiftDown event) (.isAltDown event))
                                              (.consume event)))
                        :on-action (fn [^javafx.event.ActionEvent event]
                                     (let [[set-pivot set-position] (ui/user-data (.getSource event) ::preset-modifiers)]
                                       (apply-preset! (.getSource event) preset set-pivot set-position)))}))
                gui-rect/presets)}
             (when enabled
               {:fx/type fxui/grid :spacing :small
                :children
                (mapv (fn [index]
                        (let [maximum (>= (long index) 2)
                              axis (mod (long index) 2)
                              field (if maximum :rect-anchor-max :rect-anchor-min)
                              values (if maximum anchor-max anchor-min)]
                          {:fx/type fxui/vertical :spacing :small
                           :grid-pane/column (long index) :grid-pane/row 0
                           :children
                           [{:fx/type fxui/label :text (str (if maximum "Max " "Min ") (if (zero? (long axis)) "X" "Y"))}
                            {:fx/type fxui/value-field :id (str "gui-rect-" (name field) "-" axis)
                             :pref-column-count 3 :min-width 0.0 :value (values axis)
                             :to-string #(format "%.2f" (double %))
                             :to-value #(try
                                          (let [value (Double/parseDouble %)]
                                            (when (and (Double/isFinite value)
                                                       (if maximum (<= (double (anchor-min axis)) value)
                                                           (<= value (double (anchor-max axis))))) value))
                                          (catch NumberFormatException _ nil))
                             :on-value-changed
                             (fn [value]
                               (when-not (animation-preview-active? app-view)
                                 (commit! [[node-id :position (g/node-value node-id :rect-position)]
                                           [node-id :manual-size (g/node-value node-id :rect-size)]
                                           [node-id :rect-reference (g/node-value node-id :rect-parent)]
                                           [node-id field (assoc values axis value)]]
                                          (localization/message "gui-layout.operation"))))}]}))
                      (range 4))})
             {:fx/type fxui/check-box :id "gui-rect-enabled" :selected enabled
              :text (message localization-state "parent-relative")
              :on-selected-changed
              (fn [value]
                (when-not (animation-preview-active? app-view)
                  (commit! [[node-id :position (g/node-value node-id :rect-position)]
                            [node-id :manual-size (g/node-value node-id :rect-size)]
                            [node-id :rect-reference (g/node-value node-id :rect-parent)]
                            [node-id :rect-transform value]] (localization/message "gui-layout.operation"))))}
             (when-not enabled (render-grid [:x-anchor :y-anchor]))])}}))

(defn- rect-fields [node-id app-view read-only localization-state]
  (let [parent (g/node-value node-id :rect-parent)
        position (g/node-value node-id :rect-position)
        size (g/node-value node-id :rect-size)
        pivot (pivot-points (g/node-value node-id :pivot))
        anchor-min (g/node-value node-id :rect-anchor-min)
        anchor-max (g/node-value node-id :rect-anchor-max)
        offsets (gui-rect/offsets position size pivot anchor-min anchor-max parent)
        commit-geometry (fn [{:keys [position size]}]
                          (when-not (animation-preview-active? app-view)
                            (commit! [[node-id :position position] [node-id :manual-size size]
                                      [node-id :rect-reference parent]] (localization/message "gui-layout.operation"))))]
    {:fx/type fxui/grid :spacing :small :h-box/hgrow :always :min-width 0.0
     :column-constraints [{:fx/type :column-constraints :hgrow :always :min-width 0.0}
                          {:fx/type :column-constraints :hgrow :always :min-width 0.0}]
     :children
     (into []
           (mapcat
             (fn [axis]
               (let [stretch (not= (anchor-min axis) (anchor-max axis))]
                 (mapv (fn [row]
                         (let [label (if stretch
                                       (get-in [["left" "right"] ["bottom" "top"]] [axis row])
                                       (get-in [["pos-x" "width"] ["pos-y" "height"]] [axis row]))
                               index (+ (long axis) (* (long row) 2))
                               value (if stretch (offsets index)
                                         (if (zero? (long row))
                                           (- (double (position axis))
                                              (* (- (double (anchor-min axis)) (double (parent (+ (long axis) 2)))) (double (parent axis))))
                                           (size axis)))]
                           {:fx/type fxui/vertical :spacing :small
                            :grid-pane/column axis :grid-pane/row row :min-width 0.0
                            :children [{:fx/type fxui/label :text (message localization-state label)}
                                       {:fx/type fxui/value-field :id (str "gui-rect-" label)
                                        :min-width 0.0 :pref-column-count 6 :disable read-only
                                        :value value :to-string #(format "%.2f" (double %))
                                        :to-value #(try (let [n (Double/parseDouble %)] (when (Double/isFinite n) n)) (catch NumberFormatException _ nil))
                                        :on-value-changed
                                        (fn [value]
                                          (commit-geometry
                                            (if stretch
                                              (gui-rect/from-offsets (assoc offsets index value) position size pivot anchor-min anchor-max parent)
                                              (if (zero? (long row))
                                                {:position (assoc position axis (+ (double value) (* (- (double (anchor-min axis)) (double (parent (+ (long axis) 2)))) (double (parent axis))))) :size size}
                                                {:position position :size (assoc size axis (max 0.0 (double value)))}))))}]}))
                       [0 1]))))
           [0 1])}))

(defn inspector-view [coalesced context localization-state]
  (let [entries (:properties coalesced)
        node-ids (:original-node-ids coalesced)
        {:keys [app-view render-property-grid]} context]
    (when (and (= 1 (count node-ids)) (contains? entries :pivot) (contains? entries :x-anchor)
               (or (contains? entries :manual-size) (contains? entries :texture-size)))
      (let [keep-appearance (or (g/user-data app-view ::keep-appearance) (atom true))
            _ (g/user-data! app-view ::keep-appearance keep-appearance)
            selected-pivot (properties/unify-values (get-in entries [:pivot :values]))
            selected-x (properties/unify-values (get-in entries [:x-anchor :values]))
            selected-y (properties/unify-values (get-in entries [:y-anchor :values]))
            read-only (boolean (or (animation-preview-active? app-view)
                                   (coll/any? properties/read-only? (mapv entries [:pivot :position :manual-size]))))
            presets [:pivot-nw :pivot-n :pivot-ne :pivot-w :pivot-center :pivot-e :pivot-sw :pivot-s :pivot-se]
            visible-properties (into #{} (mapcat #(if (properties/category? %) (subvec % 1) [%])) (:display-order coalesced))
            render-grid (fn [keys]
                          (when render-property-grid
                            (-> (render-property-grid (into [] (comp (filter visible-properties) (map #(vector % (entries %)))) keys))
                                (assoc :min-width 0.0)
                                (assoc-in [:column-constraints 1 :min-width] 0.0))))
            rect-enabled (g/node-value (first node-ids) :rect-transform)
            layout (:current-layout (g/node-value (first node-ids) :trivial-gui-scene-info))
            preset-label (fn [kind pivot]
                           (message localization-state
                                    (if (and (= :anchor kind) (= :pivot-center pivot))
                                      "no-anchor"
                                      (name pivot))))]
        {:fx/type fxui/vertical
         :id "gui-layout-inspector"
         :fx/key node-ids
         :min-width 0.0
         :spacing :small
         :children
         (into [] (remove nil?)
               [(render-grid [:id :enabled :visible])
                {:fx/type fxui/horizontal :alignment :center-left :spacing :small
                 :children [{:fx/type fxui/label :text (message localization-state "rect-transform") :style-class "property-category"}
                            {:fx/type fxui/label :text "ⓘ" :color :hint
                             :tooltip (message localization-state "native-anchors")}
                            {:fx/type :region :h-box/hgrow :always}
                            {:fx/type fxui/label :color :hint
                             :text (if (= "" layout) (message localization-state "default-layout") layout)
                             :tooltip (str (message localization-state "current-layout") " " layout)}
                            {:fx/type fxui/toggle-button :id "gui-layout-rect-tool"
                             :text (message localization-state "rect-tool") :disable read-only
                             :selected (= :gui-rect (:active-tool context (g/node-value app-view :active-tool)))
                             :tooltip (message localization-state "drag-help")
                             :on-action (fn [_]
                                          (when-not (animation-preview-active? app-view)
                                            (g/transact {:undoable false}
                                              (g/set-property app-view :active-tool
                                                (if (= :gui-rect (g/node-value app-view :active-tool)) :move :gui-rect)))))}]}
                {:fx/type fxui/horizontal :spacing :small
                 :children
                 (into
                   [{:fx/type fxui/vertical :spacing :small
                     :children
                     (mapv
                       (fn [kind]
                         (let [selected (if (= :pivot kind)
                                          selected-pivot
                                          (coll/first-where
                                            (fn [pivot]
                                              (let [[x y] (pivot-points pivot)]
                                                (and (= selected-x (case x 0.0 :xanchor-left 1.0 :xanchor-right :xanchor-none))
                                                     (= selected-y (case y 0.0 :yanchor-bottom 1.0 :yanchor-top :yanchor-none)))))
                                            presets))]
                           {:fx/type fxui/menu-button
                            :id (str "gui-layout-" (name kind) "-presets")
                            :style-class (cond-> ["gui-layout-preset-menu"]
                                           (coll/any? #(properties/overridden? (entries %))
                                                      (if (= :pivot kind) [:pivot] [:x-anchor :y-anchor]))
                                           (conj "overridden"))
                            :disable read-only
                            :content-display :top
                            :graphic (if (and (= :anchor kind) rect-enabled)
                                       (rect-preset-graphic (g/node-value (first node-ids) :rect-anchor-min)
                                                            (g/node-value (first node-ids) :rect-anchor-max))
                                       (preset-graphic selected))
                            :text (if (and (= :anchor kind) rect-enabled) (message localization-state "anchor") (preset-label kind selected))
                            :tooltip (str (message localization-state (name kind)) ": " (preset-label kind selected))
                            :items
                            (if (= :anchor kind)
                              [(rect-preset-popup (first node-ids) app-view localization-state render-grid)]
                              [{:fx/type :custom-menu-item :hide-on-click false
                                :style-class ["menu-item" "custom-menu-item" "gui-layout-preset-popup"]
                                :content
                                {:fx/type fxui/vertical :spacing :small :padding :small
                                 :children
                                 (cond->
                                   [{:fx/type fxui/label :text (message localization-state (name kind))}
                                    {:fx/type fxui/grid :spacing :small
                                     :children
                                     (into []
                                           (map-indexed
                                             (fn [index pivot]
                                               (let [[x y] (pivot-points pivot)
                                                     x-anchor (case x 0.0 :xanchor-left 1.0 :xanchor-right :xanchor-none)
                                                     y-anchor (case y 0.0 :yanchor-bottom 1.0 :yanchor-top :yanchor-none)]
                                                 {:fx/type fxui/toggle-button
                                                  :id (str "gui-layout-" (name kind) "-" (name pivot))
                                                  :style-class "gui-layout-preset-cell"
                                                  :content-display :top :graphic (preset-graphic pivot)
                                                  :text (preset-label kind pivot)
                                                  :selected (= pivot selected)
                                                  :grid-pane/column (mod (long index) 3) :grid-pane/row (quot (long index) 3)
                                                  :on-action
                                                  (fn [event]
                                                    (when-not (animation-preview-active? app-view)
                                                      (commit! (if (= :pivot kind)
                                                                 (pivot-changes (first node-ids) pivot @keep-appearance (g/make-evaluation-context))
                                                                 [[(first node-ids) :x-anchor x-anchor] [(first node-ids) :y-anchor y-anchor]])
                                                               (localization/message "gui-layout.operation")))
                                                    (.hide (.getWindow (.getScene ^Node (.getSource ^javafx.event.ActionEvent event)))))})))
                                           presets)}]
                                   render-property-grid
                                   (conj (render-grid (if (= :pivot kind) [:pivot] [:x-anchor :y-anchor])))
                                   (= :pivot kind)
                                   (conj {:fx/type fxui/check-box :id "gui-layout-keep-appearance"
                                          :text (message localization-state "keep-appearance")
                                          :selected @keep-appearance :on-selected-changed #(reset! keep-appearance %)}))}}])}))
                       [:anchor :pivot])}]
                   (keep identity)
                   [(if rect-enabled
                      (rect-fields (first node-ids) app-view read-only localization-state)
                      (some-> (render-grid [:position :manual-size :texture-size :size-mode]) (assoc :h-box/hgrow :always)))])}
                (render-grid [:rotation :scale])])}))))

(defn- project-point [camera viewport ^Matrix4d transform [x y]]
  (let [point (Point3d. (double x) (double y) 0.0)]
    (.transform transform point)
    (let [projected (camera/camera-project camera viewport point)]
      [(.x projected) (.y projected)])))

(defn- unproject-point [camera viewport ^Matrix4d transform [x y]]
  ;; Intersect the mouse ray with the node's local XY plane. This also handles
  ;; rotated parents, non-uniform scale, and perspective cameras.
  (let [inverse (doto (Matrix4d. transform) (.invert))
        near (camera/camera-unproject camera viewport (Point3d. (double x) (double y) 0.0))
        far (camera/camera-unproject camera viewport (Point3d. (double x) (double y) 1.0))]
    (.transform inverse near)
    (.transform inverse far)
    (let [dz (- (.z far) (.z near))
          t (if (< (Math/abs dz) 1.0e-9) 0.0 (/ (- (.z near)) dz))]
      [(+ (.x near) (* t (- (.x far) (.x near))))
       (+ (.y near) (* t (- (.y far) (.y near))))])))

(defn- stroke-polygon! [^GraphicsContext gc points]
  (.strokePolygon gc (double-array (mapv first points)) (double-array (mapv second points)) (count points)))

(defn- inside-rect? [corners [x y]]
  (let [[[left bottom] _ [right top]] corners]
    (and (<= (double left) (double x) (double right))
         (<= (double bottom) (double y) (double top)))))

(defn- control-target? [target pane]
  (loop [target target]
    (cond
      (identical? target pane) false
      (instance? Control target) true
      (instance? Node target) (recur (.getParent ^Node target))
      :else false)))

(defn- custom-pivots-atom [app-view]
  (or (g/user-data app-view ::custom-pivots)
      (let [pivots (atom {})]
        (g/user-data! app-view ::custom-pivots pivots)
        pivots)))

(defn- scene-aabb-impl [scene include-pose]
  (let [pose-mat (when (and include-pose (:pose scene))
                   (pose/matrix (:pose scene)))
        aabb (:aabb scene)
        own-aabb (if (and aabb (not (geom/predefined-aabb? aabb)))
                   aabb
                   geom/null-aabb)
        combined (reduce (fn [acc child]
                           (let [child-aabb (scene-aabb-impl child true)]
                             (if (geom/predefined-aabb? child-aabb)
                               acc
                               (geom/aabb-union acc child-aabb))))
                         own-aabb
                         (:children scene))]
    (if (and pose-mat (not (geom/predefined-aabb? combined)))
      (geom/aabb-transform combined pose-mat)
      combined)))

(defn- local-scene-aabb ^AABB [scene]
  (when (map? scene)
    (let [aabb (scene-aabb-impl scene false)]
      (when-not (geom/predefined-aabb? aabb)
        aabb))))

(defn- distance-2d ^double [[x1 y1] [x2 y2]]
  (Math/hypot (- (double x2) (double x1)) (- (double y2) (double y1))))

(defn- point-segment-distance ^double [[px py] [ax ay] [bx by]]
  (let [px (double px)
        py (double py)
        ax (double ax)
        ay (double ay)
        bx (double bx)
        by (double by)
        vx (- bx ax)
        vy (- by ay)
        len-sq (+ (* vx vx) (* vy vy))]
    (if (< len-sq 1.0e-9)
      (Math/hypot (- px ax) (- py ay))
      (let [t (max 0.0 (min 1.0 (/ (+ (* (- px ax) vx) (* (- py ay) vy)) len-sq)))
            cx (+ ax (* t vx))
            cy (+ ay (* t vy))]
        (Math/hypot (- px cx) (- py cy))))))

(defn- rect-edges [corners]
  [[[0 -1] (nth corners 0) (nth corners 1)]
   [[1 0] (nth corners 1) (nth corners 2)]
   [[0 1] (nth corners 2) (nth corners 3)]
   [[-1 0] (nth corners 3) (nth corners 0)]])

(defn- screen-rect-spans [corners]
  [(distance-2d (nth corners 0) (nth corners 1))
   (distance-2d (nth corners 1) (nth corners 2))])

(defn- handle-list [geom-pivot size camera viewport transform]
  (let [[left bottom] (first (rect-corners-for-pivot geom-pivot size))
        width (double (first size))
        height (double (second size))]
    (mapv (fn [[hx hy]]
            (let [x (+ (double left) (* (/ (+ (double hx) 1.0) 2.0) width))
                  y (+ (double bottom) (* (/ (+ (double hy) 1.0) 2.0) height))]
              {:direction [hx hy]
               :point (project-point camera viewport transform [x y])}))
          [[-1 -1] [1 -1] [1 1] [-1 1] [0 -1] [1 0] [0 1] [-1 0]])))

(defn- snap-points-screen [geom-pivot size camera viewport transform]
  (let [[left bottom] (first (rect-corners-for-pivot geom-pivot size))
        width (double (first size))
        height (double (second size))]
    (mapv (fn [[sx sy :as coords]]
            {:coords coords
             :point (project-point camera viewport transform
                                   [(+ (double left) (* (double sx) width))
                                    (+ (double bottom) (* (double sy) height))])})
          snap-pivot-coords)))

(defn- nearest-native-pivot [normalized]
  (key (apply min-key
              (fn [[_ coords]]
                (reduce + 0.0 (mapv (fn [a b] (let [d (- (double a) (double b))] (* d d))) coords normalized)))
              pivot-points)))

(defn snap-custom-pivot
  "Snap a normalized pivot coordinate to the nine standard points when within
  screen-space tolerance or when force-snap is true; otherwise round to 0.01."
  [normalized screen-point snap-points force-snap]
  (let [nearest (when (coll/not-empty snap-points)
                  (apply min-key #(distance-2d screen-point (:point %)) snap-points))]
    (if (and nearest (or force-snap (<= (distance-2d screen-point (:point nearest)) 10.0)))
      (:coords nearest)
      (let [[nx ny] normalized
            round2 (fn ^double [^double v]
                     (/ (Math/rint (* (max -0.5 (min 1.5 v)) 100.0)) 100.0))]
        [(round2 (double nx)) (round2 (double ny))]))))

(defn- hit-test-rect [data point ctrl-down]
  (when data
    (let [[x y] point
          corners (:corners data)
          [span-x span-y] (screen-rect-spans corners)
          handle (coll/first-where
                   (fn [{[hx hy] :point}]
                     (and (< (Math/abs (- (double x) (double hx))) 8.0)
                          (< (Math/abs (- (double y) (double hy))) 8.0)))
                   (:handles data))
          [px py] (:pivot data)
          pivot-hit (and (or ctrl-down (>= (max (double span-x) (double span-y)) 24.0))
                         (< (distance-2d point [px py]) 9.0))]
      (cond
        handle
        {:kind :resize :handle (:direction handle)}

        pivot-hit
        {:kind :pivot}

        :else
        (let [edge-hit
              (coll/first-where
                (fn [[[hx _] p0 p1]]
                  (let [perp-span (if (zero? (long hx)) (double span-y) (double span-x))
                        tol (min 6.0 (max 3.0 (* 0.25 perp-span)))]
                    (<= (point-segment-distance point p0 p1) tol)))
                (rect-edges corners))]
          (if edge-hit
            {:kind :resize :handle (first edge-hit)}
            (let [local (unproject-point (:camera data) (:viewport data) (:transform data) point)
                  local-corners (rect-corners-for-pivot (:geom-pivot data) (:size data))
                  inside (inside-rect? local-corners local)]
              (cond
                (and inside (:has-position data))
                {:kind :move}

                (and (not inside) (:has-position data) (:has-rotation data))
                (when-let [corner-idx (coll/first-where
                                        (fn [idx]
                                          (let [d (distance-2d point (nth corners idx))]
                                            (and (>= d 8.0) (<= d 22.0))))
                                        (range 4))]
                  {:kind :rotate :corner-index corner-idx})))))))))

(defn- slice9-guide-lines [geom-pivot size slice9 camera viewport transform]
  (when (and slice9 (coll/any? #(pos? (double %)) slice9))
    (let [[l t r b] slice9
          [[left bottom] _ [right top]] (rect-corners-for-pivot geom-pivot size)
          left (double left)
          bottom (double bottom)
          right (double right)
          top (double top)
          l (double l)
          t (double t)
          r (double r)
          b (double b)]
      (cond-> []
        (pos? l) (conj [(project-point camera viewport transform [(+ left l) bottom])
                        (project-point camera viewport transform [(+ left l) top])])
        (pos? r) (conj [(project-point camera viewport transform [(- right r) bottom])
                        (project-point camera viewport transform [(- right r) top])])
        (pos? b) (conj [(project-point camera viewport transform [left (+ bottom b)])
                        (project-point camera viewport transform [right (+ bottom b)])])
        (pos? t) (conj [(project-point camera viewport transform [left (- top t)])
                        (project-point camera viewport transform [right (- top t)])])))))

(defn- draw! [^Canvas canvas data hover drag]
  (let [gc (.getGraphicsContext2D canvas)]
    (.clearRect gc 0.0 0.0 (.getWidth canvas) (.getHeight canvas))
    (when data
      (let [{:keys [corners handles pivot parent-corners display-size guides anchor slice9-lines snap-points tool-pivot]} data
            active-kind (or (:kind drag) (:kind hover))
            active-handle (or (:handle drag) (:handle hover))
            active-corner (or (:corner-index drag) (:corner-index hover))]
        (.setLineWidth gc 1.0)
        (.setStroke gc (Color/web "#92a1b0"))
        (.setLineDashes gc (double-array [4.0 4.0]))
        (when parent-corners (stroke-polygon! gc parent-corners))
        (doseq [{[x1 y1] :from [x2 y2] :to label :label} guides]
          (.strokeLine gc (double x1) (double y1) (double x2) (double y2))
          (.setFill gc (Color/web "#aebbc8"))
          (.fillText gc label (+ 5.0 (/ (+ (double x1) (double x2)) 2.0))
                     (- (/ (+ (double y1) (double y2)) 2.0) 5.0)))
        (when (coll/not-empty slice9-lines)
          (.setStroke gc (Color/web "#66c2ff" 0.45))
          (doseq [[[x1 y1] [x2 y2]] slice9-lines]
            (.strokeLine gc (double x1) (double y1) (double x2) (double y2))))
        (.setLineDashes gc (double-array []))
        (when anchor
          (let [[x y] anchor]
            (.setStroke gc (Color/web "#7be3b1"))
            (stroke-polygon! gc [[(- (double x) 6.0) y] [x (- (double y) 6.0)]
                                 [(+ (double x) 6.0) y] [x (+ (double y) 6.0)]])))
        (.setLineWidth gc 1.2)
        (.setStroke gc (Color/web "#50bfff"))
        (stroke-polygon! gc corners)
        ;; Highlight hovered or actively dragged edge, plus opposite fixed anchor edge during resize.
        (when (and (= :resize active-kind) active-handle)
          (let [[hx hy] active-handle
                hx (long hx)
                hy (long hy)]
            (doseq [[[ex ey] [x1 y1] [x2 y2]] (rect-edges corners)]
              (let [ex (long ex)
                    ey (long ey)
                    dragged-edge (or (and (not (zero? hx)) (= ex hx))
                                     (and (not (zero? hy)) (= ey hy)))
                    opposite-edge (and drag
                                       (not (:around-pivot drag))
                                       (or (and (not (zero? hx)) (= ex (- hx)))
                                           (and (not (zero? hy)) (= ey (- hy)))))]
                (cond
                  dragged-edge
                  (do
                    (.setLineWidth gc 2.2)
                    (.setStroke gc (Color/web "#ffe07d"))
                    (.strokeLine gc (double x1) (double y1) (double x2) (double y2)))

                  opposite-edge
                  (do
                    (.setLineWidth gc 1.6)
                    (.setStroke gc (Color/web "#7be3b1" 0.85))
                    (.strokeLine gc (double x1) (double y1) (double x2) (double y2))))))))
        (.setLineWidth gc 1.0)
        (doseq [{:keys [direction] [x y] :point} handles
                :let [highlighted (and (= :resize active-kind) (= direction active-handle))
                      half (if highlighted 4.5 3.5)
                      side (* 2.0 half)]]
          (.setFill gc (if highlighted (Color/web "#ffe07d") (Color/web "#172532")))
          (.setStroke gc (if highlighted (Color/web "#ffffff") (Color/web "#50bfff")))
          (.fillRect gc (- (double x) half) (- (double y) half) side side)
          (.strokeRect gc (- (double x) half) (- (double y) half) side side))
        ;; Show 9 snap points while dragging pivot.
        (when (= :pivot (:kind drag))
          (doseq [{:keys [coords] [sx sy] :point} snap-points
                  :let [snapped (= coords tool-pivot)]]
            (.setFill gc (if snapped (Color/web "#ffce70") (Color/web "#172532" 0.75)))
            (.setStroke gc (Color/web "#ffce70" (if snapped 1.0 0.6)))
            (.fillOval gc (- (double sx) 3.5) (- (double sy) 3.5) 7.0 7.0)
            (.strokeOval gc (- (double sx) 3.5) (- (double sy) 3.5) 7.0 7.0)))
        ;; Show subtle rotation indicator when hovering or dragging a corner rotate zone.
        (when (and (= :rotate active-kind) (some? active-corner))
          (let [[cx cy] (nth corners active-corner)]
            (.setLineWidth gc 1.5)
            (.setStroke gc (Color/web "#ffce70"))
            (.strokeOval gc (- (double cx) 13.0) (- (double cy) 13.0) 26.0 26.0)))
        ;; Draw yellow pivot crosshair.
        (let [[x y] pivot
              pivot-active (or (= :pivot active-kind) (and drag (:around-pivot drag)) (= :rotate active-kind))]
          (.setLineWidth gc (if pivot-active 1.8 1.2))
          (when pivot-active
            (.setFill gc (Color/web "#ffce70" 0.35))
            (.fillOval gc (- (double x) 6.5) (- (double y) 6.5) 13.0 13.0))
          (.setStroke gc (Color/web "#ffce70"))
          (.strokeOval gc (- (double x) 5.0) (- (double y) 5.0) 10.0 10.0)
          (.strokeLine gc (- (double x) 8.0) (double y) (+ (double x) 8.0) (double y))
          (.strokeLine gc (double x) (- (double y) 8.0) (double x) (+ (double y) 8.0)))
        ;; Size / pivot / angle readout.
        (let [[x y] (nth corners 3)
              label (cond
                      (= :pivot (:kind drag))
                      (format "Pivot %.2f, %.2f" (double (first tool-pivot)) (double (second tool-pivot)))

                      (and (= :rotate (:kind drag)) (:angle-deg drag))
                      (format "%.1f°" (double (:angle-deg drag)))

                      :else
                      (format "%.1f × %.1f" (double (first display-size)) (double (second display-size))))]
          (.setFill gc (Color/web "#d8efff"))
          (.fillText gc label (+ (double x) 8.0) (- (double y) 10.0)))))))

(defn- resolve-target-data [view-id resource-node app-view id entries renderable ec]
  (let [camera (g/node-value view-id :camera ec)
        viewport (g/node-value view-id :viewport ec)
        transform (:world-transform renderable)
        preview-overrides (g/node-value view-id :preview-overrides ec)]
    (when (and transform (> (Math/abs (.determinant ^Matrix4d transform)) 1.0e-12))
      (let [gui-ids (when (g/has-output? (g/node-type* resource-node) :node-ids)
                      (g/node-value resource-node :node-ids ec))
            is-gui (and gui-ids
                        (coll/any? #(= id %) (coll/vals gui-ids))
                        (contains? entries :manual-size)
                        (contains? entries :pivot)
                        (contains? entries :x-anchor)
                        (not (properties/read-only? (:manual-size entries))))
            has-position (and (contains? entries :position)
                              (not (properties/read-only? (:position entries))))
            has-rotation (and (contains? entries :rotation)
                              (not (properties/read-only? (:rotation entries))))
            has-scale (and (contains? entries :scale)
                           (not (properties/read-only? (:scale entries))))
            direct-overrides (get preview-overrides id)
            position (when has-position
                       (get direct-overrides :position (:value (:position entries))))
            rotation (if has-rotation
                       (get direct-overrides :rotation (:value (:rotation entries)))
                       [0.0 0.0 0.0 1.0])
            scale (if has-scale
                    (get direct-overrides :scale (:value (:scale entries)))
                    [1.0 1.0 1.0])
            custom-pivots @(custom-pivots-atom app-view)
            build-result
            (fn build-result [{:keys [target-kind size display-size geom-pivot tool-pivot pivot-value
                                      size-mode slice9 parent-corners guides anchor layout
                                      native-pivot target-position target-rotation target-scale]}]
              (let [corners (rect-corners-for-pivot geom-pivot size)
                    [left bottom] (first corners)
                    pivot-local [(+ (double left) (* (double (first tool-pivot)) (double (first size))))
                                 (+ (double bottom) (* (double (second tool-pivot)) (double (second size))))]]
                {:id id
                 :target-kind target-kind
                 :layout layout
                 :size size
                 :display-size (or display-size size)
                 :geom-pivot geom-pivot
                 :tool-pivot tool-pivot
                 :pivot-value pivot-value
                 :native-pivot native-pivot
                 :transform transform
                 :camera camera
                 :viewport viewport
                 :position (or target-position position)
                 :has-position (boolean (or target-position has-position))
                 :rotation (or target-rotation rotation)
                 :has-rotation (boolean (or (= :gui target-kind) has-rotation))
                 :scale (or target-scale scale)
                 :size-mode size-mode
                 :slice9 slice9
                 :corners (mapv #(project-point camera viewport transform %) corners)
                 :pivot (project-point camera viewport transform pivot-local)
                 :parent-corners parent-corners
                 :guides guides
                 :anchor anchor
                 :slice9-lines (slice9-guide-lines geom-pivot size slice9 camera viewport transform)
                 :snap-points (snap-points-screen geom-pivot size camera viewport transform)
                 :handles (handle-list geom-pivot size camera viewport transform)}))]
        (cond
          is-gui
          (let [overrides (get-in preview-overrides [id :graph-properties])
                size (get overrides :manual-size (node-size id entries ec))
                pivot (get overrides :pivot (g/node-value id :pivot ec))
                pivot-coords (pivot-points pivot)
                parent (get gui-ids (g/node-value id :parent ec))
                parent-entries (when parent (:properties (g/node-value parent :_properties ec)))
                parent-size (when (contains? parent-entries :manual-size) (node-size parent parent-entries ec))
                {:keys [width height]} (g/node-value resource-node :scene-dims ec)
                reference-corners (if parent-size
                                    (rect-corners (g/node-value parent :pivot ec) parent-size)
                                    [[0.0 0.0] [(double width) 0.0] [(double width) (double height)] [0.0 (double height)]])
                reference-transform (if parent-size (:parent-world-transform renderable) (doto (Matrix4d.) (.setIdentity)))
                gui-position (get overrides :position (g/node-value id :rect-position ec))
                gui-rotation (get overrides :rotation (g/node-value id :rotation ec))
                gui-scale (get overrides :scale (g/node-value id :scale ec))]
            (build-result
              {:target-kind :gui
               :layout (:current-layout (g/node-value id :trivial-gui-scene-info ec))
               :size size
               :geom-pivot pivot-coords
               :tool-pivot pivot-coords
               :pivot-value pivot
               :native-pivot true
               :target-position gui-position
               :target-rotation gui-rotation
               :target-scale gui-scale
               :size-mode (get-in entries [:size-mode :value])
               :parent-corners (mapv #(project-point camera viewport reference-transform %) reference-corners)
               :guides (when (or parent-size (not parent))
                         (let [[x y] gui-position
                               [left bottom] (first reference-corners)
                               from (project-point camera viewport transform [0.0 0.0])]
                           [{:from from :to (project-point camera viewport reference-transform [left y])
                             :label (format "X %.1f" (- (double x) (double left)))}
                            {:from from :to (project-point camera viewport reference-transform [x bottom])
                             :label (format "Y %.1f" (- (double y) (double bottom)))}]))
               :anchor (let [x-anchor (g/node-value id :x-anchor ec)
                             y-anchor (g/node-value id :y-anchor ec)]
                         (when (or (not= :xanchor-none x-anchor) (not= :yanchor-none y-anchor))
                           (project-point camera viewport (doto (Matrix4d.) (.setIdentity))
                                          [(case x-anchor :xanchor-left 0.0 :xanchor-right (double width) (/ (double width) 2.0))
                                           (case y-anchor :yanchor-bottom 0.0 :yanchor-top (double height) (/ (double height) 2.0))])))}))

          ;; SpriteNode or EmbeddedComponent wrapping SpriteNode
          (and (contains? entries :size)
               (contains? entries :manual-size)
               (contains? entries :size-mode)
               (contains? entries :slice9)
               (not (properties/read-only? (:manual-size entries)))
               (not (properties/read-only? (:size-mode entries))))
          (let [base-size (:value (:size entries))
                size (get direct-overrides :size base-size)
                [w h] size
                [bw bh] base-size]
            (when (and (pos? (double w)) (pos? (double h)))
              (let [sprite-id (or (:node-id (:size entries)) id)
                    aabb (when (g/has-output? (g/node-type* (:basis ec) sprite-id) :aabb)
                           (g/node-value sprite-id :aabb ec))
                    geom-pivot (if (and aabb (not (geom/predefined-aabb? aabb))
                                        (pos? (double bw)) (pos? (double bh)))
                                 [(/ (- (.x ^Point3d (.min ^AABB aabb))) (double bw))
                                  (/ (- (.y ^Point3d (.min ^AABB aabb))) (double bh))]
                                 [0.5 0.5])
                    tool-pivot (get custom-pivots id geom-pivot)]
                (build-result
                  {:target-kind :sprite
                   :size size
                   :geom-pivot geom-pivot
                   :tool-pivot tool-pivot
                   :native-pivot false
                   :size-mode (get direct-overrides :size-mode (:value (:size-mode entries)))
                   :slice9 (:value (:slice9 entries))}))))

          ;; LabelNode or EmbeddedComponent wrapping LabelNode
          (and (contains? entries :size)
               (contains? entries :pivot)
               (contains? entries :text)
               (not (properties/read-only? (:size entries))))
          (let [size (get direct-overrides :size (:value (:size entries)))
                pivot (get direct-overrides :pivot (:value (:pivot entries)))
                pivot-coords (pivot-points pivot)]
            (when (and pivot-coords (pos? (double (first size))) (pos? (double (second size))))
              (build-result
                {:target-kind :label
                 :size size
                 :geom-pivot pivot-coords
                 :tool-pivot pivot-coords
                 :pivot-value pivot
                 :native-pivot true})))

          ;; Collision BoxShape
          (and (contains? entries :dimensions)
               has-position
               (not (properties/read-only? (:dimensions entries))))
          (let [size (get direct-overrides :dimensions (:value (:dimensions entries)))]
            (when (and (pos? (double (first size))) (pos? (double (second size))))
              (build-result
                {:target-kind :box-shape
                 :size size
                 :geom-pivot [0.5 0.5]
                 :tool-pivot (get custom-pivots id [0.5 0.5])
                 :native-pivot false})))

          ;; Generic scalable scene node (e.g. GameObject instance or ReferencedComponent)
          (and has-position has-scale
               (g/has-output? (g/node-type* (:basis ec) id) :scene))
          (when-let [^AABB aabb (local-scene-aabb (g/node-value id :scene ec))]
            (let [min-p ^Point3d (.min aabb)
                  max-p ^Point3d (.max aabb)
                  bw (- (.x max-p) (.x min-p))
                  bh (- (.y max-p) (.y min-p))
                  bd (- (.z max-p) (.z min-p))]
              (when (and (> bw 1.0e-6) (> bh 1.0e-6))
                (let [geom-pivot [(/ (- (.x min-p)) bw) (/ (- (.y min-p)) bh)]
                      tool-pivot (get custom-pivots id geom-pivot)
                      [sx sy sz] scale]
                  (build-result
                    {:target-kind :scale
                     :size [bw bh bd]
                     :display-size [(* (Math/abs (double sx)) bw)
                                    (* (Math/abs (double sy)) bh)
                                    (* (Math/abs (double sz)) bd)]
                     :geom-pivot geom-pivot
                     :tool-pivot tool-pivot
                     :native-pivot false}))))))))))

(defn- selection-data [view-id resource-node app-view]
  (when (and app-view view-id resource-node
             (g/node-by-id app-view)
             (g/node-by-id view-id)
             (g/node-by-id resource-node)
             (= :gui-rect (g/node-value app-view :active-tool))
             (not (g/node-value view-id :animation-preview-active)))
    (g/with-auto-evaluation-context ec
      (let [selection (g/node-value view-id :selection ec)
            id (when (= 1 (count selection)) (first selection))]
        (when (and id (g/node-by-id (:basis ec) id))
          (let [entries (:properties (g/node-value id :_properties ec))
                renderable (first (g/node-value view-id :selected-renderables ec))]
            (when (and entries renderable)
              (resolve-target-data view-id resource-node app-view id entries renderable ec))))))))

(defn- snap-delta-2d [[dx dy] snap-pixels]
  (if snap-pixels
    [(Math/rint (double dx)) (Math/rint (double dy))]
    [(double dx) (double dy)]))

(defn- drag-changes-and-overrides [drag point ^MouseEvent event snap-pixels ec]
  (let [{:keys [id target-kind start handle geom-pivot tool-pivot pivot-value size position rotation scale size-mode kind has-position]} drag
        raw-delta (mapv - point start)
        pixel-snap (and snap-pixels (not= :scale target-kind))
        shift (.isShiftDown event)
        alt (.isAltDown event)]
    (case kind
      :pivot
      (let [[left bottom] (first (rect-corners-for-pivot geom-pivot size))
            [width height] size
            normalized [(/ (- (double (first point)) (double left)) (max 1.0 (double width)))
                        (/ (- (double (second point)) (double bottom)) (max 1.0 (double height)))]]
        (case target-kind
          :gui
          (let [changes (cond-> (pivot-changes id (nearest-native-pivot normalized) true ec)
                          (g/node-value id :rect-transform ec)
                          (conj [id :rect-reference (g/node-value id :rect-parent ec)]))]
            {:changes changes})

          :label
          (let [next-pivot (nearest-native-pivot normalized)
                delta (pivot-delta size pivot-value next-pivot)
                changes (cond-> [[id :pivot next-pivot]]
                          has-position
                          (conj [id :position (mapv + position (local-delta->parent rotation scale delta))]))]
            {:changes changes
             :overrides {id (cond-> {:pivot next-pivot}
                              has-position
                              (assoc :position (mapv + position (local-delta->parent rotation scale delta))))}})

          ;; Custom tool pivot for :sprite, :box-shape, :scale
          (let [next-pivot (snap-custom-pivot normalized (:screen-point drag) (:snap-points drag) shift)]
            {:custom-pivot next-pivot})))

      :move
      (let [[dx dy] (snap-delta-2d raw-delta pixel-snap)
            delta (if shift
                    (if (> (Math/abs (double dx)) (Math/abs (double dy))) [dx 0.0 0.0] [0.0 dy 0.0])
                    [dx dy 0.0])
            next-pos (mapv + position (local-delta->parent rotation scale delta))]
        (case target-kind
          :gui
          {:changes (cond-> [[id :position next-pos]]
                      (g/node-value id :rect-transform ec)
                      (conj [id :rect-reference (g/node-value id :rect-parent ec)]))}

          {:changes [[id :position next-pos]]
           :overrides {id {:position next-pos}}}))

      :rotate
      (let [[left bottom] (first (rect-corners-for-pivot geom-pivot size))
            pivot-local-x (+ (double left) (* (double (first tool-pivot)) (double (first size))))
            pivot-local-y (+ (double bottom) (* (double (second tool-pivot)) (double (second size))))
            start-angle (Math/atan2 (- (double (second start)) pivot-local-y)
                                    (- (double (first start)) pivot-local-x))
            curr-angle (Math/atan2 (- (double (second point)) pivot-local-y)
                                   (- (double (first point)) pivot-local-x))
            raw-angle (- curr-angle start-angle)
            angle (if shift
                    (let [step (Math/toRadians 15.0)]
                      (* step (Math/rint (/ raw-angle step))))
                    raw-angle)
            {:keys [rotation delta]} (rotate-rect-around-pivot geom-pivot tool-pivot size rotation scale angle)
            next-pos (mapv + position delta)
            angle-deg (Math/toDegrees angle)]
        (case target-kind
          :gui
          {:changes (cond-> [[id :rotation rotation] [id :position next-pos]]
                      (g/node-value id :rect-transform ec)
                      (conj [id :rect-reference (g/node-value id :rect-parent ec)]))
           :angle-deg angle-deg}

          {:changes [[id :rotation rotation] [id :position next-pos]]
           :overrides {id {:rotation rotation :position next-pos}}
           :angle-deg angle-deg}))

      :resize
      (let [drag-delta (snap-delta-2d raw-delta pixel-snap)
            around-pivot (or alt (not has-position))
            {:keys [size delta]} (resize-rect-geometry geom-pivot tool-pivot size handle drag-delta shift around-pivot)
            next-pos (when has-position
                       (mapv + position (local-delta->parent rotation scale delta)))]
        (case target-kind
          :gui
          (let [changes (into (cond-> []
                                size-mode (conj [id :size-mode :size-mode-manual])
                                true (conj [id :manual-size size]
                                           [id :position next-pos]))
                              (child-compensation id delta ec))]
            {:changes (cond-> changes
                        (g/node-value id :rect-transform ec)
                        (conj [id :rect-reference (g/node-value id :rect-parent ec)]))
             :around-pivot around-pivot})

          :sprite
          (let [changes (cond-> []
                          (not= :size-mode-manual size-mode) (conj [id :size-mode :size-mode-manual])
                          true (conj [id :manual-size size])
                          has-position (conj [id :position next-pos]))]
            {:changes changes
             :overrides {id (cond-> {:size size :size-mode :size-mode-manual}
                              has-position (assoc :position next-pos))}
             :around-pivot around-pivot})

          :label
          (let [changes (cond-> [[id :size size]]
                          has-position (conj [id :position next-pos]))]
            {:changes changes
             :overrides {id (cond-> {:size size}
                              has-position (assoc :position next-pos))}
             :around-pivot around-pivot})

          :box-shape
          {:changes [[id :dimensions size] [id :position next-pos]]
           :overrides {id {:dimensions size :position next-pos}}
           :around-pivot around-pivot}

          :scale
          (let [[bw bh] (:size drag)
                [nw nh] size
                [sx sy sz] scale
                next-scale [(* (double sx) (/ (double nw) (double bw)))
                            (* (double sy) (/ (double nh) (double bh)))
                            (double sz)]]
            {:changes [[id :scale next-scale] [id :position next-pos]]
             :overrides {id {:scale next-scale :position next-pos}}
             :around-pivot around-pivot}))))))

(defn attach! [^Parent scene-content view-id resource-node {:keys [app-view ^Tab tab prefs]}]
  (when-let [^Pane pane (when scene-content
                          (if (= "scene-view-anchor-pane" (.getId scene-content))
                            scene-content
                            (.lookup scene-content "#scene-view-anchor-pane")))]
    (let [canvas (doto (Canvas.) (.setId "gui-layout-overlay") (.setManaged false) (.setMouseTransparent true))
          controller (g/node-value view-id :tool-controller-id)
          state (atom {:data nil :drag nil :hover nil})
          clear! (fn clear-drag! []
                   (when (:drag @state)
                     (swap! state assoc :drag nil)
                     (g/transact {:undoable false} (g/set-property controller :preview-overrides nil))))
          focus-listener (reify ChangeListener
                           (changed [_ _ _ focused]
                             (when-not focused (clear!))))
          refresh! (fn refresh-overlay! []
                     (let [window (some-> pane .getScene .getWindow)
                           ^Window previous (:window @state)]
                       (when-not (identical? previous window)
                         (when previous (.removeListener (.focusedProperty previous) focus-listener))
                         (when window (.addListener (.focusedProperty window) focus-listener))
                         (swap! state assoc :window window)))
                     (let [data (selection-data view-id resource-node app-view)
                           size [(.getWidth pane) (.getHeight pane)]]
                       (when (and (:drag @state)
                                  (not= (select-keys data [:id :layout :target-kind])
                                        (select-keys (:drag @state) [:id :layout :target-kind])))
                         (clear!))
                       (let [hover (when data (:hover @state))
                             drag (:drag @state)
                             render-key [data size hover (select-keys drag [:kind :handle :corner-index :around-pivot :angle-deg])]]
                         (when (not= render-key (:render-key @state))
                           (swap! state assoc :data data :canvas-size size :hover hover :render-key render-key)
                           (.setWidth canvas (first size))
                           (.setHeight canvas (second size))
                           (draw! canvas data hover drag)))))
          mouse-point (fn [^MouseEvent event]
                        (let [point (.sceneToLocal pane (.getSceneX event) (.getSceneY event))]
                          [(.getX point) (.getY point)]))
          moved (ui/event-handler event
                  (when (and (not (:drag @state))
                             (not (control-target? (.getTarget ^MouseEvent event) pane)))
                    (let [data (:data @state)
                          next-hover (when data
                                       (hit-test-rect data (mouse-point event) (.isControlDown ^MouseEvent event)))]
                      (when (not= next-hover (:hover @state))
                        (swap! state assoc :hover next-hover)
                        (refresh!)))))
          exited (ui/event-handler _event
                   (when (:hover @state)
                     (swap! state assoc :hover nil)
                     (refresh!)))
          pressed (ui/event-handler event
                    (when (and (not (:replaying @state))
                               (= MouseButton/PRIMARY (.getButton ^MouseEvent event))
                               (not (.isAltDown ^MouseEvent event))
                               (not (control-target? (.getTarget ^MouseEvent event) pane)))
                      (let [data (:data @state)
                            point (mouse-point event)
                            hit (hit-test-rect data point (.isControlDown ^MouseEvent event))]
                        (when hit
                          (.requestFocus pane)
                          (if (and (= :pivot (:kind hit))
                                   (not (:native-pivot data))
                                   (>= (.getClickCount ^MouseEvent event) 2))
                            (do
                              (swap! (custom-pivots-atom app-view) dissoc (:id data))
                              (refresh!)
                              (.consume ^MouseEvent event))
                            (let [local (unproject-point (:camera data) (:viewport data) (:transform data) point)]
                              (swap! state assoc :drag (assoc data
                                                         :kind (:kind hit)
                                                         :handle (:handle hit)
                                                         :corner-index (:corner-index hit)
                                                         :original-tool-pivot (:tool-pivot data)
                                                         :start local
                                                         :press-event event))
                              (refresh!)
                              (.consume ^MouseEvent event)))))))
          dragged (ui/event-handler event
                    (when-let [{:keys [camera viewport transform target-kind] :as drag} (:drag @state)]
                      (let [screen-point (mouse-point event)
                            point (unproject-point camera viewport transform screen-point)
                            ec (g/make-evaluation-context)
                            snap-pixels (boolean (when prefs (scene-tools/move-whole-pixels? prefs)))
                            {:keys [changes overrides custom-pivot around-pivot angle-deg]}
                            (drag-changes-and-overrides (assoc drag :screen-point screen-point) point event snap-pixels ec)]
                        (if custom-pivot
                          (do
                            (swap! (custom-pivots-atom app-view) assoc (:id drag) custom-pivot)
                            (swap! state assoc :drag (assoc drag :tool-pivot custom-pivot))
                            (refresh!))
                          (let [preview-overrides
                                (if (= :gui target-kind)
                                  (reduce (fn [result [node property value]]
                                            (-> result
                                                (assoc-in [node :layout] (:layout drag))
                                                (assoc-in [node :graph-properties property] value)))
                                          {} changes)
                                  overrides)]
                            (swap! state assoc :drag (assoc drag
                                                       :changes changes
                                                       :around-pivot around-pivot
                                                       :angle-deg angle-deg))
                            (g/transact {:undoable false} (g/set-property controller :preview-overrides preview-overrides))
                            (refresh!)))
                        (.consume ^MouseEvent event))))
          released (ui/event-handler event
                     (when-let [drag (:drag @state)]
                       (try
                         (when (coll/not-empty (:changes drag))
                           (commit! (:changes drag)
                                    (localization/message (if (= :gui (:target-kind drag))
                                                            "gui-layout.operation"
                                                            "gui-layout.scene-operation"))))
                         (finally (clear!)))
                       (refresh!)
                       (when (and (= :move (:kind drag)) (nil? (:changes drag)))
                         ;; The overlay owns drags; replay a stationary click
                         ;; through the ordinary scene selection pipeline.
                         (swap! state assoc :replaying true)
                         (try
                           (Event/fireEvent pane (.copyFor ^MouseEvent (:press-event drag) pane pane))
                           (Event/fireEvent pane (.copyFor ^MouseEvent event pane pane))
                           (finally (swap! state dissoc :replaying))))
                       (.consume ^MouseEvent event)))
          key-pressed (ui/event-handler event
                        (when (and (:drag @state) (= KeyCode/ESCAPE (.getCode ^KeyEvent event)))
                          (when (and (= :pivot (:kind (:drag @state))) (not (:native-pivot (:drag @state))))
                            (let [{:keys [id geom-pivot original-tool-pivot]} (:drag @state)]
                              (if (= original-tool-pivot geom-pivot)
                                (swap! (custom-pivots-atom app-view) dissoc id)
                                (swap! (custom-pivots-atom app-view) assoc id original-tool-pivot))))
                          (clear!)
                          (refresh!)
                          (.consume ^KeyEvent event)))
          tab-listener (reify ChangeListener
                         (changed [_ _ _ selected]
                           (when-not selected
                             (clear!))))]
      (.add (.getChildren pane) canvas)
      (.addEventFilter pane MouseEvent/MOUSE_MOVED moved)
      (.addEventFilter pane MouseEvent/MOUSE_EXITED exited)
      (.addEventFilter pane MouseEvent/MOUSE_PRESSED pressed)
      (.addEventFilter pane MouseEvent/MOUSE_DRAGGED dragged)
      (.addEventFilter pane MouseEvent/MOUSE_RELEASED released)
      (.addEventFilter pane KeyEvent/KEY_PRESSED key-pressed)
      (when tab (.addListener (.selectedProperty tab) tab-listener))
      {:refresh! refresh!
       :state state
       :dispose! (fn dispose-rect-tool! []
                   (clear!)
                   (when tab (.removeListener (.selectedProperty tab) tab-listener))
                   (when-let [^Window window (:window @state)]
                     (.removeListener (.focusedProperty window) focus-listener))
                   (.removeEventFilter pane MouseEvent/MOUSE_MOVED moved)
                   (.removeEventFilter pane MouseEvent/MOUSE_EXITED exited)
                   (.removeEventFilter pane MouseEvent/MOUSE_PRESSED pressed)
                   (.removeEventFilter pane MouseEvent/MOUSE_DRAGGED dragged)
                   (.removeEventFilter pane MouseEvent/MOUSE_RELEASED released)
                   (.removeEventFilter pane KeyEvent/KEY_PRESSED key-pressed)
                   (.remove (.getChildren pane) canvas))})))
