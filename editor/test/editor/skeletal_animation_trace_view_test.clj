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

(ns editor.skeletal-animation-trace-view-test
  (:require [cljfx.plorer :as plorer]
            [clojure.test :refer [deftest is]]
            [editor.skeletal-animation-data :as data]
            [editor.skeletal-animation-smart-mesh :as smart]
            [editor.skeletal-animation-trace-view :as trace]
            [editor.ui :as ui]
            [util.coll :as coll])
  (:import [java.awt.image BufferedImage]
           [java.io File]
           [javax.imageio ImageIO]
           [javafx.scene.layout StackPane]))

;; A cancelled in-flight preview must never commit, and opening a replacement
;; preview removes the previous input-catching pane from the viewport.
(deftest isolated-preview-lifetime-test
  (let [file (File/createTempFile "trace-preview-test-" ".png")
        started (promise) release (promise) completed (promise) commits (atom [])]
    (try
      (ImageIO/write (BufferedImage. 4 4 BufferedImage/TYPE_INT_ARGB) "png" file)
      (let [host (ui/run-now (StackPane.))
            old (ui/run-now (trace/show! {:host host :image-url (str (.toURI file)) :tr identity :breadcrumb "root"
                                          :propose (fn pending-proposal [_] (deliver started true) @release)
                                          :apply-result (fn record-commit [result _] (swap! commits conj result))}))]
        (is (= true (deref started 5000 :timeout)))
        (add-watch (:state old) ::complete (fn signal-complete [_ _ before after] (when (and (:busy before) (not (:busy after))) (deliver completed true))))
        (let [replacement (ui/run-now (trace/show! {:host host :image-url (str (.toURI file)) :tr identity :breadcrumb "root"
                                                    :propose (fn invalid-proposal [_] (throw (ex-info "invalid" {})))
                                                    :apply-result (fn unexpected-commit [& _] (throw (AssertionError.)))}))]
          (is (:closed @(:state old)))
          (is (= 1 (ui/run-now (count (.getChildren host)))))
          (deliver release {:preview {:uvs [0 0 1 0 0 1] :triangles [0 1 2] :constrained-edges [[0 1] [1 2] [2 0]]} :report {"vertices" 3}})
          (is (= true (deref completed 5000 :timeout)))
          (is (nil? (:result @(:state old))))
          (is (= [] @commits))
          (ui/run-now ((:close replacement)))
          (is (zero? (ui/run-now (count (.getChildren host)))))))
      (finally (deliver release {}) (.delete file)))))

;; Persist integers, migrate old ratio values, and clamp edited count/range
;; values before they reach the asynchronous proposal worker.
(deftest integer-settings-test
  (let [settings (trace/normalize-settings {"detail" 21.1 "concavity" 59.7 "uniform" 0.31 "alpha" 8.0
                                            "bone-count" 100.0 "control-count" 1.2})]
    (is (= 21 (get settings "detail")))
    (is (= 60 (get settings "concavity")))
    (is (= 31 (get settings "uniform-percent")))
    (is (not (contains? settings "uniform")))
    (is (= 32 (get settings "bone-count")))
    (is (= 2 (get settings "control-count")))
    (is (coll/every? integer? (coll/vals settings)))
    (is (= settings (trace/normalize-settings settings)))))

;; The loading badge stays above the panel during work; stale results never
;; enable Apply. Fractional input rounds on commit and same-value edits do not
;; enqueue another expensive proposal. Errors clear loading and keep Apply off.
(deftest integer-input-and-loading-test
  (let [file (File/createTempFile "trace-controls-test-" ".png")
        started (promise) release (promise) finished (promise) calls (atom [])]
    (try
      (ImageIO/write (BufferedImage. 4 4 BufferedImage/TYPE_INT_ARGB) "png" file)
      (let [preview (ui/run-now (trace/show! {:host (StackPane.) :image-url (str (.toURI file)) :tr identity
                                              :settings {"detail" 21.1 "uniform" 0.31}
                                              :propose (fn pending-proposal [settings]
                                                         (swap! calls conj settings)
                                                         (deliver started true) @release
                                                         (throw (ex-info "test-error" {})))
                                              :apply-result (fn unexpected-commit [& _] (throw (AssertionError.)))}))
            state (:state preview) node (:node preview)]
        (is (= true (deref started 5000 :timeout)))
        (ui/run-now
          (let [field ^javafx.scene.control.TextField (.lookup node "#skeletal-trace-number-detail")
                version (:version @state)]
            (is (= "21" (.getText field)))
            (is (.isVisible (.lookup node "#skeletal-trace-loading")))
            (is (.isDisabled (.lookup node "#skeletal-trace-confirm")))
            (.setText field "21.1")
            (javafx.event.Event/fireEvent field (javafx.event.ActionEvent.))
            (is (= "21" (.getText field)))
            (is (= version (:version @state)))
            (.setText field "27.6")
            (javafx.event.Event/fireEvent field (javafx.event.ActionEvent.))
            (is (= "28" (.getText field)))
            (is (= 28 (get-in @state [:settings "detail"])))
            (.setText field "NaN")
            (javafx.event.Event/fireEvent field (javafx.event.ActionEvent.))
            (is (= "28" (.getText field)))))
        (add-watch state ::finished (fn signal-finished [_ _ before after]
                                      (when (and (:busy before) (not (:busy after)) (= 2 (count @calls))) (deliver finished true))))
        (deliver release true)
        (is (= true (deref finished 5000 :timeout)))
        (ui/run-now
          (is (= 2 (count @calls)))
          (is (= 28 (get (peek @calls) "detail")))
          (is (not (.isVisible (.lookup node "#skeletal-trace-loading"))))
          (is (.isDisabled (.lookup node "#skeletal-trace-confirm")))
          ((:close preview))))
      (finally (deliver release true) (.delete file)))))

(defn- await-preview! [preview predicate]
  (let [completed (promise)
        state (:state preview)
        check (fn check-preview [_ _ _ after]
                (when (and (not (:busy after)) (not (:pending after))
                           (nil? (:manual-input after)) (predicate after))
                  (deliver completed true)))]
    (add-watch state ::await-edit check)
    (check nil nil nil @state)
    (try (is (= true (deref completed 10000 :timeout)))
         (finally (remove-watch state ::await-edit)))))

;; Exercise actual preview mouse/keyboard events. Edits stay isolated, invalid
;; deletion keeps the valid result, undo/redo works, and cancel never commits.
(deftest preview-topology-mouse-and-history-test
  (let [file (File/createTempFile "trace-edit-ui-" ".png")
        commits (atom [])
        doc (data/add-slot (data/new-document "trace-edit")
                           {:id "mesh" :bone "root"
                            :attachment {:type "mesh" :path "/image.png" :width 10.0 :height 10.0
                                         :vertices [0.0 0.0 10.0 0.0 0.0 10.0]
                                         :uvs [0.0 0.0 1.0 0.0 0.0 1.0] :triangles [0 1 2]
                                         :constrained-edges [[0 1] [1 2] [2 0]]}})
        initial {:document doc :preview (get-in doc [:slots 0 :attachment]) :report {"vertices" 3}}]
    (ImageIO/write (BufferedImage. 10 10 BufferedImage/TYPE_INT_ARGB) "png" file)
    (let [[stage preview] (ui/run-now
                            (let [host (StackPane.)
                                  stage (doto (javafx.stage.Stage.)
                                          (.setScene (javafx.scene.Scene. host 700 700)) (.show))
                                  preview (trace/show! {:host host :image-url (str (.toURI file)) :tr identity
                                                        :propose (fn initial-preview [_] initial)
                                                        :revise (fn revise-preview [result edit] (smart/revise-trace result "mesh" edit))
                                                        :apply-result (fn commit-preview [result _] (swap! commits conj result))})]
                              (.applyCss host) (.layout host)
                              [stage preview]))
          state (:state preview) node (:node preview)
          fire (fn fire-control [id]
                 (javafx.event.Event/fireEvent (.lookup node id) (javafx.event.ActionEvent.)))]
      (try
        (await-preview! preview :result)
        (ui/run-now
          (plorer/mouse-click! stage [15.0 15.0] :secondary)
          (is (= :insert (:edit-mode @state)))
          (plorer/mouse-press! stage [15.0 15.0] :secondary)
          (plorer/mouse-move! stage [30.0 30.0])
          (plorer/mouse-release! stage [30.0 30.0] :secondary)
          (is (= :insert (:edit-mode @state)))
          (plorer/mouse-click! stage [15.0 15.0] :secondary)
          (is (= :delete (:edit-mode @state)))
          (plorer/mouse-click! stage [15.0 15.0] :secondary)
          (is (= :modify (:edit-mode @state)))
          (plorer/key-press! stage :meta)
          (plorer/mouse-click! stage (first (:screen-points @state)) :primary)
          (plorer/mouse-click! stage (second (:screen-points @state)) :primary)
          (plorer/key-release! stage :meta)
          (is (= #{0 1} (:selected @state)))
          (plorer/mouse-click! stage [15.0 15.0] :primary)
          (is (= #{} (:selected @state))))
        (ui/run-now
          (fire "#skeletal-trace-create")
          (let [[x y w h] (:view-transform @state)]
            (plorer/mouse-click! stage [(+ x (* w 0.25)) (+ y (* h 0.25))] :primary)))
        (await-preview! preview #(= 4 (get-in % [:result :report "vertices"])))
        (is (= 1 (count (:history @state))))
        (is (= [] @commits))
        (doseq [tool ["#skeletal-trace-adjust" "#skeletal-trace-create"]]
          (ui/run-now
            (fire tool)
            (let [[x y] (nth (:screen-points @state) 3)
                  canvas (.lookup node "#skeletal-trace-canvas")]
              (javafx.event.Event/fireEvent canvas
                                            (javafx.scene.input.MouseEvent. javafx.scene.input.MouseEvent/MOUSE_PRESSED
                                                                            x y x y javafx.scene.input.MouseButton/PRIMARY 2
                                                                            false false false false true false false false false false nil))))
          (await-preview! preview #(= 3 (get-in % [:result :report "vertices"])))
          (ui/run-now
            (plorer/key-press! stage :meta) (plorer/key-tap! stage :z) (plorer/key-release! stage :meta))
          (is (= 4 (get-in @state [:result :report "vertices"]))))
        (ui/run-now
          (fire "#skeletal-trace-adjust")
          ;; Start a fresh gesture after the double-click above.
          (plorer/mouse-click! stage [15.0 15.0] :primary)
          (let [[x y] (nth (:screen-points @state) 3)]
            (plorer/mouse-press! stage [x y] :primary)
            (plorer/mouse-move! stage [(+ x 8) (+ y 4)])
            (plorer/mouse-release! stage [(+ x 8) (+ y 4)] :primary)))
        (await-preview! preview #(= 2 (count (:history %))))
        (ui/run-now
          (fire "#skeletal-trace-create")
          (let [start (first (:screen-points @state)) end (nth (:screen-points @state) 3)]
            (plorer/mouse-press! stage start :primary)
            (plorer/mouse-move! stage end)
            (plorer/mouse-release! stage end :primary)))
        (await-preview! preview #(contains? (set (get-in % [:result :preview :constrained-edges])) [0 3]))
        (ui/run-now
          (fire "#skeletal-trace-delete")
          (let [start (first (:screen-points @state)) end (nth (:screen-points @state) 3)
                middle (mapv #(/ (+ %1 %2) 2.0) start end)]
            (plorer/mouse-click! stage middle :primary)))
        (await-preview! preview #(not (contains? (set (get-in % [:result :preview :constrained-edges])) [0 3])))
        ;; Shift constrains a new edge and disables nearby-vertex snapping.
        ;; Starting exactly on an existing point must not create a duplicate.
        (let [before (:result @state)]
          (ui/run-now
            (fire "#skeletal-trace-create")
            (let [[x y] (first (:screen-points @state))]
              (plorer/key-press! stage :shift)
              (plorer/mouse-press! stage [x y] :primary)
              (plorer/mouse-move! stage [(+ x 70) (+ y 15)])
              (plorer/mouse-release! stage [(+ x 70) (+ y 15)] :primary)
              (plorer/key-release! stage :shift)))
          (await-preview! preview #(= 5 (get-in % [:result :report "vertices"])))
          (is (= 3 (count (filterv #(zero? (second %))
                                   (vec (partitionv 2 (get-in @state [:result :preview :uvs])))))))
          (ui/run-now
            (plorer/key-press! stage :meta)
            (plorer/key-tap! stage :z)
            (plorer/key-release! stage :meta))
          (is (= before (:result @state))))
        (let [moved (:result @state)]
          (ui/run-now
            (fire "#skeletal-trace-delete")
            (plorer/mouse-click! stage (nth (:screen-points @state) 3) :primary))
          (await-preview! preview #(= 3 (get-in % [:result :report "vertices"])))
          (ui/run-now
            (plorer/key-press! stage :meta)
            (plorer/key-tap! stage :z)
            (plorer/key-release! stage :meta))
          (is (= moved (:result @state)))
          (ui/run-now
            (plorer/key-press! stage :meta)
            (plorer/key-press! stage :shift)
            (plorer/key-tap! stage :z)
            (plorer/key-release! stage :shift)
            (plorer/key-release! stage :meta))
          (is (= 3 (get-in @state [:result :report "vertices"]))))
        (let [before (:result @state) history (:history @state)]
          (ui/run-now
            (fire "#skeletal-trace-adjust")
            (plorer/mouse-click! stage (first (:screen-points @state)) :primary)
            (plorer/key-tap! stage :delete))
          (await-preview! preview #(and (= before (:result %)) (not (:busy %))))
          (is (= history (:history @state)))
          (is (not (ui/run-now (.isDisabled (.lookup node "#skeletal-trace-confirm"))))))
        (ui/run-now (fire "#skeletal-trace-cancel"))
        (is (= [] @commits))
        (doseq [key [:space :escape]]
          (let [other (ui/run-now
                        (trace/show! {:host (.getRoot (.getScene stage)) :image-url (str (.toURI file)) :tr identity
                                      :propose (fn exit-proposal [_] initial)
                                      :revise (fn revise-exit [result edit] (smart/revise-trace result "mesh" edit))
                                      :apply-result (fn exit-commit [result _] (swap! commits conj result))}))]
            (await-preview! other :result)
            (ui/run-now
              (javafx.event.Event/fireEvent (.lookup (:node other) "#skeletal-trace-create") (javafx.event.ActionEvent.))
              (let [[x y w h] (:view-transform @(:state other))]
                (plorer/mouse-click! stage [(+ x (* w 0.25)) (+ y (* h 0.25))] :primary)))
            (await-preview! other #(= 4 (get-in % [:result :report "vertices"])))
            (ui/run-now (plorer/key-tap! stage key))
            (is (:closed @(:state other)))
            (is (= 4 (get-in (peek @commits) [:report "vertices"])))))
        (is (= 2 (count @commits)))
        (finally (ui/run-now ((:close preview)) (.close stage)) (.delete file))))))

;; Double-clicking any visible edge inserts a point without changing tools.
;; Continuing the same press drags it; insertion plus movement undo atomically.
(deftest edge-double-click-insert-and-drag-test
  (let [file (File/createTempFile "trace-edge-gesture-" ".png")
        doc (data/add-slot (data/new-document "edge-gesture")
                           {:id "mesh" :bone "root"
                            :attachment {:type "mesh" :path "/image.png" :width 10.0 :height 10.0
                                         :vertices [0.0 0.0 10.0 0.0 10.0 10.0 0.0 10.0]
                                         :uvs [0.0 0.0 1.0 0.0 1.0 1.0 0.0 1.0] :triangles [0 1 2 0 2 3]
                                         :constrained-edges [[0 1] [1 2] [2 3] [3 0]]}})
        initial {:document doc :preview (get-in doc [:slots 0 :attachment]) :report {"vertices" 4}}]
    (ImageIO/write (BufferedImage. 10 10 BufferedImage/TYPE_INT_ARGB) "png" file)
    (doseq [[tool point target] [["adjust" [0.5 0.0] [0.5 0.08]]
                                 ["create" [0.5 0.0] [0.5 0.08]]
                                 ["adjust" [0.5 0.5] [0.55 0.53]]]]
      (let [[stage preview] (ui/run-now
                              (let [host (StackPane.)
                                    stage (doto (javafx.stage.Stage.)
                                            (.setScene (javafx.scene.Scene. host 700 700)) (.show))
                                    preview (trace/show! {:host host :image-url (str (.toURI file)) :tr identity
                                                          :topology-mode true
                                                          :propose (fn edge-proposal [_] initial)
                                                          :revise (fn edge-revision [result edit] (smart/revise-trace result "mesh" edit))
                                                          :apply-result (fn unexpected-commit [& _] (throw (AssertionError.)))})]
                                (.applyCss host) (.layout host)
                                [stage preview]))
            state (:state preview) node (:node preview)]
        (try
          (await-preview! preview :result)
          (ui/run-now
            (is (= "edit-mesh" (.getText ^javafx.scene.control.Label (.lookup node "#skeletal-trace-title"))))
            (is (nil? (.lookup node "#skeletal-trace-detail")))
            (is (nil? (.lookup node "#skeletal-trace-refresh")))
            (javafx.event.Event/fireEvent (.lookup node (str "#skeletal-trace-" tool)) (javafx.event.ActionEvent.))
            (.setSelected ^javafx.scene.control.CheckBox (.lookup node "#skeletal-trace-triangles") true)
            (let [[left top width height] (:view-transform @state)
                  [u v] point [tu tv] target
                  x (+ left (* u width)) y (+ top (* v height))
                  tx (+ left (* tu width)) ty (+ top (* tv height))
                  canvas (.lookup node "#skeletal-trace-canvas")]
              (plorer/mouse-press! stage [x y] :primary)
              (javafx.event.Event/fireEvent canvas
                                            (javafx.scene.input.MouseEvent. javafx.scene.input.MouseEvent/MOUSE_PRESSED
                                                                            x y x y javafx.scene.input.MouseButton/PRIMARY 2
                                                                            false false false false true false false false false false nil))
              (is (some? (:insert-drag @state)))
              (is (= :modify (:edit-mode @state)))
              (plorer/mouse-move! stage [tx ty])
              (is (= 4 (get-in @state [:result :report "vertices"])))
              (plorer/mouse-release! stage [tx ty] :primary)))
          (await-preview! preview #(= 5 (get-in % [:result :report "vertices"])))
          (is (= 1 (count (:history @state))))
          (is (= 1 (count (:selected @state))))
          (let [index (first (:selected @state))
                uv (subvec (get-in @state [:result :preview :uvs]) (* 2 index) (+ 2 (* 2 index)))]
            (is (coll/every? #(< (abs %) 1.0e-6) (mapv - uv target))))
          (ui/run-now
            (plorer/key-press! stage :meta) (plorer/key-tap! stage :z) (plorer/key-release! stage :meta))
          (is (= doc (get-in @state [:result :document])))
          (ui/run-now
            (plorer/key-press! stage :meta) (plorer/key-press! stage :shift)
            (plorer/key-tap! stage :z)
            (plorer/key-release! stage :shift) (plorer/key-release! stage :meta))
          (is (= 5 (get-in @state [:result :report "vertices"])))
          (finally (ui/run-now ((:close preview)) (.close stage))))))
    (.delete file)))
