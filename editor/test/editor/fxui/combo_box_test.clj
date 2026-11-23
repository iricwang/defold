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

(ns editor.fxui.combo-box-test
  (:require [clojure.test :refer :all]
            [editor.fxui.combo-box :as fxui.combo-box])
  (:import [javafx.scene.input MouseButton MouseEvent]
           [javafx.scene.layout HBox]))

(defn- make-mouse-pressed-event
  ^MouseEvent [source]
  (MouseEvent. source source MouseEvent/MOUSE_PRESSED
               0.0 0.0 0.0 0.0
               MouseButton/PRIMARY 1
               false false false false
               true false false false false false nil))

;; Verifies focus transitions for show-on-focus false and true, guarding against
;; focus gain hiding an already-opened popup when an inactive window activates.
(deftest focus-change-popup-visibility-test
  (let [handle-focused-changed #'fxui.combo-box/handle-focused-changed
        state (atom {:showing true :filter-text ""})
        swap-state #(apply swap! state %&)]
    (handle-focused-changed false swap-state true)
    (is (true? (:showing @state)))
    (handle-focused-changed false swap-state false)
    (is (false? (:showing @state)))
    (handle-focused-changed true swap-state true)
    (is (true? (:showing @state)))
    (handle-focused-changed true swap-state false)
    (is (false? (:showing @state)))))

;; Verifies pressing an unfocused show-on-focus combo box keeps the popup open,
;; guarding against focus-gain show immediately followed by a toggle back to hidden.
(deftest mouse-pressed-show-on-focus-first-click-test
  (let [handle-focused-changed #'fxui.combo-box/handle-focused-changed
        handle-mouse-pressed #'fxui.combo-box/handle-mouse-pressed
        state (atom {:showing false :filter-text ""})
        swap-state #(apply swap! state %&)
        focused (atom false)
        node (proxy [HBox] []
               (requestFocus []
                 (when-not @focused
                   (reset! focused true)
                   (handle-focused-changed true swap-state true))))]
    (let [first-press (make-mouse-pressed-event node)]
      (handle-mouse-pressed true swap-state first-press)
      (is (.isConsumed first-press))
      (is (true? (:showing @state))))
    ;; Subsequent clicks on an unfocused-by-property node still open cleanly, while
    ;; toggle on an already-showing non-show-on-focus combo box closes it.
    (let [close-press (make-mouse-pressed-event node)]
      (handle-mouse-pressed false swap-state close-press)
      (is (.isConsumed close-press))
      (is (false? (:showing @state))))))
