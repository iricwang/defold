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

(ns editor.gui-layout-test
  (:require [clojure.test :refer [deftest is]]
            [dynamo.graph :as g]
            [editor.geom :as geom]
            [editor.gui-layout :as layout]
            [editor.keymap :as keymap]
            [editor.sprite :as sprite]
            [editor.ui :as ui]
            [integration.test-util :as test-util])
  (:import [editor.types AABB]
           [javafx.event ActionEvent]
           [javafx.scene Scene]
           [javafx.scene.control ToggleButton]
           [javafx.scene.input KeyCode KeyEvent MouseButton MouseEvent]
           [javafx.scene.layout VBox]
           [javax.vecmath Point3d]))

;; Every native pivot preserves the rectangle when its position is compensated.
(deftest pivot-preserves-corners
  (doseq [[old] layout/pivot-points
          [new] layout/pivot-points]
    (let [size [120.0 75.0 0.0]
          delta (subvec (layout/pivot-delta size old new) 0 2)]
      (is (= (layout/rect-corners old size)
             (mapv #(mapv + delta %) (layout/rect-corners new size)))))))

;; All eight handles keep the opposite edge/corner fixed for all native pivots.
(deftest resize-keeps-opposite-edge
  (doseq [[pivot] layout/pivot-points
          [hx hy :as handle] [[-1 -1] [0 -1] [1 -1] [1 0] [1 1] [0 1] [-1 1] [-1 0]]]
    (let [old-size [120.0 75.0 0.0]
          {:keys [size delta]} (layout/resize-rect pivot old-size handle [17.0 -13.0] false)
          old-corners (layout/rect-corners pivot old-size)
          new-corners (mapv #(mapv + (subvec delta 0 2) %) (layout/rect-corners pivot size))]
      (is (= (if (neg? hx) (first (nth old-corners 1)) (ffirst old-corners))
             (if (neg? hx) (first (nth new-corners 1)) (ffirst new-corners))))
      (is (= (if (neg? hy) (second (nth old-corners 2)) (second (first old-corners)))
             (if (neg? hy) (second (nth new-corners 2)) (second (first new-corners))))))))

;; Degenerate sizes remain finite, and dragging past the opposite edge cannot mirror a node.
(deftest resize-minimum-and-aspect
  (is (= [1.0 1.0 0.0] (:size (layout/resize-rect :pivot-center [20.0 10.0 0.0] [1 1] [-100.0 -100.0] false))))
  (is (= [40.0 20.0 0.0] (:size (layout/resize-rect :pivot-center [20.0 10.0 0.0] [1 1] [20.0 3.0] true))))
  (is (= [1.0 1.0 0.0] (:size (layout/resize-rect :pivot-center [0.0 0.0 0.0] [1 1] [0.0 0.0] true)))))

;; Pivot compensation must use rotation and non-uniform scale, rather than adding world pixels.
(deftest rotated-scaled-compensation
  (let [a (/ Math/PI 4.0)
        result (layout/local-delta->parent [0.0 0.0 (Math/sin a) (Math/cos a)] [2.0 3.0 1.0] [10.0 4.0 0.0])]
    (is (< (Math/abs (+ 12.0 (double (first result)))) 1.0e-9))
    (is (< (Math/abs (- 20.0 (double (second result)))) 1.0e-9))
    (is (zero? (double (nth result 2))))))

;; Focus changes can rebuild the popup between input and action. Modifier state
;; must survive that rebuild so Shift/Alt still reach the preset transaction.
(deftest preset-modifiers-survive-render-test
  (ui/run-now
    (let [button (ToggleButton.)
          stage (ui/make-stage)
          received (atom nil)
          render-button (fn []
                          (->> (#'layout/rect-preset-popup 0 nil test-util/localization (constantly nil))
                               :content :children
                               (filterv #(= :small (:spacing %)))
                               first :children
                               (filterv #(= "gui-rect-preset-0-0" (:id %)))
                               first))]
      (.setScene stage (Scene. (doto (VBox.) (ui/children! [button]))))
      (with-redefs-fn {#'g/node-value (fn [_ property]
                                        (case property
                                          :rect-transform false
                                          :rect-anchor-min [0.0 0.0 0.0 0.0]
                                          :rect-anchor-max [0.0 0.0 0.0 0.0]))
                       #'g/make-evaluation-context (constantly nil)
                       #'layout/animation-preview-active? (constantly false)
                       #'layout/rect-preset-changes (fn [_ _ shift alt _] (reset! received [shift alt]) [])
                       #'layout/commit! (fn [_ _])}
        (fn []
          (doseq [input [:keyboard :mouse]
                  shift [false true]
                  alt [false true]
                  :when (or (= :keyboard input) shift alt)]
            (let [before (render-button)
                  event (.copyFor (KeyEvent. KeyEvent/KEY_PRESSED "" "" KeyCode/SPACE shift false alt false) button button)]
              (if (= :keyboard input)
                (do
                  ((:on-key-pressed before) event)
                  ((:on-action (render-button)) (ActionEvent. button button)))
                (let [mouse-event (.copyFor (MouseEvent. MouseEvent/MOUSE_CLICKED 0.0 0.0 0.0 0.0 MouseButton/PRIMARY 1
                                                         shift false alt false false false false false false true nil)
                                            button button)]
                  ((:on-mouse-pressed before) mouse-event)
                  ((:on-mouse-clicked (render-button)) mouse-event)))
              (is (= [shift alt] @received)))))))))

;; Dragging the top edge of a centered sprite upward keeps the bottom edge fixed while updating size and position,
;; and around-pivot mode keeps a custom tool pivot stationary (with fallback when pivot sits on the dragged edge).
(deftest resize-rect-geometry-centered-sprite-and-around-pivot-test
  (let [old-size [30.0 250.0 0.0]
        top-drag (layout/resize-rect-geometry [0.5 0.5] [0.5 0.5] old-size [0 1] [0.0 50.0] false false)]
    (is (= [30.0 300.0 0.0] (:size top-drag)))
    (is (= [0.0 25.0 0.0] (:delta top-drag))))
  (let [sym-drag (layout/resize-rect-geometry [0.5 0.5] [0.5 0.5] [30.0 250.0 0.0] [0 1] [0.0 50.0] false true)]
    (is (= [30.0 350.0 0.0] (:size sym-drag)))
    (is (= [0.0 0.0 0.0] (:delta sym-drag))))
  (let [custom-pivot [0.5 0.2]
        pivot-drag (layout/resize-rect-geometry [0.5 0.5] custom-pivot [30.0 100.0 0.0] [0 1] [0.0 40.0] false true)
        [_ next-h] (:size pivot-drag)
        [_ dy] (:delta pivot-drag)
        old-pivot-y (* (- 0.2 0.5) 100.0)
        new-pivot-y (+ (double dy) (* (- 0.2 0.5) (double next-h)))]
    (is (< (Math/abs (- 150.0 (double next-h))) 1.0e-9))
    (is (< (Math/abs (- old-pivot-y new-pivot-y)) 1.0e-9)))
  (let [edge-pivot-drag (layout/resize-rect-geometry [0.5 0.5] [0.5 0.0] [30.0 250.0 0.0] [0 -1] [0.0 -50.0] false true)]
    (is (= [30.0 300.0 0.0] (:size edge-pivot-drag)))
    (is (= [0.0 -25.0 0.0] (:delta edge-pivot-drag)))))

;; Rotating around a custom pivot keeps that pivot stationary in parent space even under non-uniform scale.
(deftest rotate-rect-around-pivot-test
  (let [geom-pivot [0.5 0.5]
        tool-pivot [0.5 0.0]
        size [30.0 250.0 0.0]
        old-pos [-164.0 125.0 -52.0]
        old-rot [0.0 0.0 0.0 1.0]
        scale [1.0 1.0 1.0]
        {:keys [rotation delta]} (layout/rotate-rect-around-pivot geom-pivot tool-pivot size old-rot scale (/ Math/PI 2.0))
        new-pos (mapv + old-pos delta)
        pivot-local [0.0 -125.0 0.0]
        old-world (mapv + old-pos (layout/local-delta->parent old-rot scale pivot-local))
        new-world (mapv + new-pos (layout/local-delta->parent rotation scale pivot-local))]
    (doseq [[a b] (map vector old-world new-world)]
      (is (< (Math/abs (- (double a) (double b))) 1.0e-9)))))

;; Custom pivot snapping locks to nearby 9-point anchors and falls back to 0.01-rounded free coordinates.
(deftest snap-custom-pivot-test
  (let [snap-points [{:coords [0.5 0.0] :point [100.0 200.0]}
                     {:coords [0.5 0.5] :point [100.0 100.0]}]]
    (is (= [0.5 0.0] (layout/snap-custom-pivot [0.49 0.02] [103.0 197.0] snap-points false)))
    (is (= [0.25 0.75] (layout/snap-custom-pivot [0.254 0.746] [50.0 50.0] snap-points false)))
    (is (= [0.5 0.5] (layout/snap-custom-pivot [0.254 0.746] [50.0 80.0] snap-points true)))))

;; Sprite live preview updates size, size-mode, 9-slice quad count, and AABB without graph mutation.
(deftest sprite-preview-renderable-test
  (let [initial-aabb (geom/make-aabb (Point3d. -15.0 -125.0 0.0) (Point3d. 15.0 125.0 0.0))
        user-data {:size [30.0 250.0 0.0]
                   :size-mode :size-mode-auto
                   :slice9 [4.0 4.0 4.0 4.0]
                   :quad-count 1}
        [^AABB next-aabb next-user-data]
        (sprite/preview-sprite-renderable initial-aabb user-data {:size [30.0 300.0 0.0]
                                                                  :size-mode :size-mode-manual})]
    (is (= [30.0 300.0 0.0] (:size next-user-data)))
    (is (= :size-mode-manual (:size-mode next-user-data)))
    (is (= 9 (:quad-count next-user-data)))
    (is (= -150.0 (.y ^Point3d (.min next-aabb))))
    (is (= 150.0 (.y ^Point3d (.max next-aabb))))))

;; Pressing T selects the Rect tool across all desktop platforms.
(deftest rect-tool-keymap-binding-test
  (doseq [os [:macos :win32 :linux]]
    (is (contains? (keymap/commands (keymap/default os) "T") :scene.select-gui-rect-tool))))
