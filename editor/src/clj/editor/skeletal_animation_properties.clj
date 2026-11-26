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

(ns editor.skeletal-animation-properties
  "Collapsible inspector groups and Spine-style icon controls. Expansion is UI state, never document data."
  (:require [editor.ui :as ui]
            [util.coll :as coll])
  (:import [javafx.beans InvalidationListener]
           [javafx.beans.value ChangeListener]
           [javafx.geometry Insets Pos]
           [javafx.scene Group Node]
           [javafx.scene.control Button ButtonBase ComboBox ContentDisplay ContextMenu Label ListCell MenuItem Tooltip]
           [javafx.scene.control.skin ComboBoxListViewSkin]
           [javafx.scene.layout HBox Priority Region StackPane VBox]
           [javafx.scene.paint Color]
           [javafx.scene.shape SVGPath StrokeLineCap StrokeLineJoin]
           [javafx.scene.text Text]
           [javafx.util StringConverter]))

(set! *warn-on-reflection* true)

(def ^:private icon-specs
  {:tab-properties [{:d "M2,4 L14,4 M2,8 L14,8 M2,12 L14,12" :stroke "#b8c0ca" :w 1.3}
                    {:d "M5,2.5 A1.5,1.5 0 1 0 5,5.5 A1.5,1.5 0 1 0 5,2.5 M11,6.5 A1.5,1.5 0 1 0 11,9.5 A1.5,1.5 0 1 0 11,6.5 M7,10.5 A1.5,1.5 0 1 0 7,13.5 A1.5,1.5 0 1 0 7,10.5"
                     :fill "#72b8e8" :stroke "#72b8e8" :w 0.6}]
   :tab-weights [{:d "M8,2 A6,6 0 1 0 14,8 L8,8 Z" :fill "#5da9d9" :stroke "#79c4f2" :w 1.0}
                 {:d "M9.5,1.5 A6,6 0 0 1 14.5,6.5 L9.5,6.5 Z" :fill "#e6bf68" :stroke "#f0cf82" :w 1.0}]
   :tab-skins [{:d "M5,2.5 L2,5.5 L4.2,7.2 L5.5,5.8 L5.5,13.5 L10.5,13.5 L10.5,5.8 L11.8,7.2 L14,5.5 L11,2.5 L9.4,3.8 C8.5,4.4 7.5,4.4 6.6,3.8 Z"
                :fill "#3a5661" :stroke "#7ecbd9" :w 1.25}]
   :lock-open [{:d "M5.5,7 L5.5,4.8 C5.5,2.6 10.5,2.6 10.5,4.8" :stroke "#adb4be" :w 1.35}
               {:d "M3.5,7.2 L12.5,7.2 L12.5,14 L3.5,14 Z" :stroke "#c8cdd5" :w 1.35}]
   :lock-closed [{:d "M5.2,7.2 L5.2,4.8 C5.2,2.4 10.8,2.4 10.8,4.8 L10.8,7.2" :stroke "#eda756" :w 1.4}
                 {:d "M3.5,7.2 L12.5,7.2 L12.5,14 L3.5,14 Z" :fill "#695134" :stroke "#eda756" :w 1.35}
                 {:d "M8,9.6 L8,11.8" :stroke "#ffd194" :w 1.4}]
   :menu-dots [{:d "M3.5,8 A1.1,1.1 0 1 0 3.5,8.01 M8,8 A1.1,1.1 0 1 0 8,8.01 M12.5,8 A1.1,1.1 0 1 0 12.5,8.01"
                :fill "#cfd4dc" :stroke "#cfd4dc" :w 1.2}]
   :chevron-down [{:d "M4.5,6 L8,10 L11.5,6" :stroke "#b8bec8" :w 1.5}]
   :chevron-right [{:d "M6,4.5 L10,8 L6,11.5" :stroke "#b8bec8" :w 1.5}]
   :auto-key [{:d "M8,3 A5,5 0 1 0 8,13 A5,5 0 1 0 8,3 Z" :fill "#e06c65" :stroke "#f08a84" :w 1.1}]
   :auto-key-off [{:d "M8,3.2 A4.8,4.8 0 1 0 8,12.8 A4.8,4.8 0 1 0 8,3.2 Z" :stroke "#adb4be" :w 1.4}
                  {:d "M8,6.2 A1.8,1.8 0 1 0 8,9.8 A1.8,1.8 0 1 0 8,6.2 Z" :fill "#adb4be"}]
   :bone [{:d "M3,3 L6.2,3.8 L12.2,9.8 L13,13 L9.8,12.2 L3.8,6.2 Z" :fill "#4c5446" :stroke "#c5d1ab" :w 1.25}]
   :slot [{:d "M8,2.2 A5.8,5.8 0 1 0 8,13.8 A5.8,5.8 0 1 0 8,2.2 Z" :stroke "#86c8d4" :w 1.3}
          {:d "M8,5.5 A2.5,2.5 0 1 0 8,10.5 A2.5,2.5 0 1 0 8,5.5 Z" :fill "#86c8d4"}]
   :region [{:d "M2.5,3.2 L13.5,3.2 L13.5,12.8 L2.5,12.8 Z" :fill "#384d54" :stroke "#86c8d4" :w 1.2}
            {:d "M3.5,11.2 L6.8,7.2 L9.5,10 L11.3,8 L13,11.2" :stroke "#b4e3eb" :w 1.2}]
   :mesh [{:d "M2.5,3 L13,2.2 L13.8,13 L3.2,13.8 Z" :fill "#364b52" :stroke "#7cd0de" :w 1.2}
          {:d "M2.5,3 L8.2,8 L13,2.2 M3.2,13.8 L8.2,8 L13.8,13" :stroke "#7cd0de" :w 1.0}]
   :linkedmesh [{:d "M2.2,3.5 L11.5,3.5 L11.5,13 L2.2,13 Z M2.2,3.5 L11.5,13 M11.5,3.5 L2.2,13" :stroke "#7cd0de" :w 1.15}
                {:d "M9.5,1.8 L14.2,1.8 L14.2,6.5 M9.5,6.5 L14.2,1.8" :stroke "#e6c86e" :w 1.25}]
   :path [{:d "M2,12.5 C4,2.5 12,13.5 14,3.5" :stroke "#8cd48e" :w 1.35}
          {:d "M1.5,11.2 L3.8,11.2 L3.8,13.5 L1.5,13.5 Z M12.2,2.2 L14.5,2.2 L14.5,4.5 L12.2,4.5 Z"
           :fill "#b7ebb9" :stroke "#8cd48e" :w 0.8}]
   :boundingbox [{:d "M2.8,3.8 L11.8,2 L14,11.6 L5.2,14 Z" :fill "#3b4f45" :stroke "#87cc96" :w 1.25}]
   :clipping [{:d "M2,4.5 L11.5,2 L14.2,10.5 L5.5,14 Z" :fill "#523d48" :stroke "#e08ba8" :w 1.2}
              {:d "M2,4.5 L14.2,10.5" :stroke "#f0b4c8" :w 1.1}]
   :ik [{:d "M2.5,12.5 L7.2,4.8 L12.8,9.2" :stroke "#e6c86e" :w 1.4}
        {:d "M10.8,10.8 L14.4,10.8 L14.4,14.4 L10.8,14.4 Z" :fill "#e6c86e" :stroke "#f5dc93" :w 0.9}]
   :transform [{:d "M3,5 L10,5 L10,12 L3,12 Z" :stroke "#72b8e8" :w 1.2}
               {:d "M6,3 L13,3 L13,10" :stroke "#c5d1ab" :w 1.2}]
   :physics [{:d "M3,3 C6,3 6,13 9,13 C12,13 12,5 14,5" :stroke "#82c8e8" :w 1.35}
             {:d "M13,5 A1.3,1.3 0 1 0 13,5.01" :fill "#e6c86e" :stroke "#e6c86e" :w 1.2}]
   :event [{:d "M2.5,2.8 L13.5,2.8 L13.5,11.2 L8,11.2 L5,14 L5,11.2 L2.5,11.2 Z" :fill "#4e445e" :stroke "#c2a6e8" :w 1.2}]
   :delete [{:d "M3,4.2 L13,4.2 M6,4.2 L6,2.5 L10,2.5 L10,4.2 M4.5,4.2 L5.1,13.5 L10.9,13.5 L11.5,4.2" :stroke "#e0847e" :w 1.25}
            {:d "M6.8,6.8 L6.8,11.2 M9.2,6.8 L9.2,11.2" :stroke "#e0847e" :w 1.1}]
   :target [{:d "M8,2.5 A5.5,5.5 0 1 0 8,13.5 A5.5,5.5 0 1 0 8,2.5 Z M8,1 L8,4.2 M8,11.8 L8,15 M1,8 L4.2,8 M11.8,8 L15,8"
             :stroke "#e6c86e" :w 1.25}
            {:d "M8,6.6 A1.4,1.4 0 1 0 8,9.4 A1.4,1.4 0 1 0 8,6.6 Z" :fill "#e6c86e"}]
   :edit-deform [{:d "M3,4 C6.5,2 9.5,6 13,4 L12,12 C8.5,14 5.5,10 2.5,12 Z" :fill "#354d54" :stroke "#7cd0de" :w 1.2}
                 {:d "M3,4 A1.2,1.2 0 1 0 3,4.01 M13,4 A1.2,1.2 0 1 0 13,4.01 M12,12 A1.2,1.2 0 1 0 12,12.01 M2.5,12 A1.2,1.2 0 1 0 2.5,12.01"
                  :fill "#e6c86e" :stroke "#e6c86e" :w 1.2}]
   :edit-mesh [{:d "M2.5,3 L13,2.5 L13.5,13 L3,13.5 Z M2.5,3 L8,8 L13,2.5 M3,13.5 L8,8 L13.5,13" :stroke "#7cd0de" :w 1.15}
               {:d "M8,6.7 A1.3,1.3 0 1 0 8,9.3 A1.3,1.3 0 1 0 8,6.7 Z" :fill "#ffffff" :stroke "#7cd0de" :w 0.9}]
   :smart-mesh [{:d "M3,13 L10.5,5.5" :stroke "#c9d0d8" :w 1.6}
                {:d "M11.5,2 L12.2,4.1 L14.4,4.8 L12.2,5.5 L11.5,7.6 L10.8,5.5 L8.6,4.8 L10.8,4.1 Z"
                 :fill "#f0cf75" :stroke "#f0cf75" :w 0.6}
                {:d "M5.5,3 L5.9,4.2 L7.1,4.6 L5.9,5 L5.5,6.2 L5.1,5 L3.9,4.6 L5.1,4.2 Z"
                 :fill "#7cd0de" :stroke "#7cd0de" :w 0.5}]
   :auto-rig [{:d "M2.5,12.5 L5.5,9.5 L9.5,8.5 L12.5,5.5" :stroke "#9ad481" :w 1.5}
              {:d "M2.5,12.5 A1.1,1.1 0 1 0 2.5,12.51 M5.5,9.5 A1.1,1.1 0 1 0 5.5,9.51 M9.5,8.5 A1.1,1.1 0 1 0 9.5,8.51"
               :fill "#d9f5cc" :stroke "#9ad481" :w 1.0}
              {:d "M12.5,1.8 L13.1,3.4 L14.7,4 L13.1,4.6 L12.5,6.2 L11.9,4.6 L10.3,4 L11.9,3.4 Z"
               :fill "#f0cf75" :stroke "#f0cf75" :w 0.5}]
   :make-mesh [{:d "M2.5,2.5 L13.5,2.5 L13.5,13.5 L2.5,13.5 Z M6.2,2.5 L6.2,13.5 M9.8,2.5 L9.8,13.5 M2.5,6.2 L13.5,6.2 M2.5,9.8 L13.5,9.8"
                :stroke "#7cd0de" :w 1.15}]
   :restore-image [{:d "M2.5,4.2 L11.5,4.2 L11.5,13.2 L2.5,13.2 Z M3.6,11.6 L6.2,8.5 L8.4,10.8 L9.8,9.4 L11,11.6"
                    :stroke "#b8c0ca" :w 1.15}
                   {:d "M13.5,6.5 A4.2,4.2 0 0 0 9.2,2.2 M9.2,2.2 L11.3,1.3 M9.2,2.2 L10.6,4.1"
                    :stroke "#ebb165" :w 1.35}]
   :weights [{:d "M8,2 A6,6 0 1 0 14,8 L8,8 Z" :fill "#4f9ad1" :stroke "#7ac2f5" :w 1.0}
             {:d "M9.4,1.6 A6,6 0 0 1 14.4,6.6 L9.4,6.6 Z" :fill "#e6bf68" :stroke "#f5d78c" :w 1.0}]
   :mesh-modify [{:d "M3.5,2 L5.2,13 L8,9.8 L12.5,9.2 Z" :fill "#557a99" :stroke "#cfe6f7" :w 1.2}]
   :mesh-create [{:d "M8,2.5 L8,13.5 M2.5,8 L13.5,8" :stroke "#95d17d" :w 1.7}]
   :mesh-delete [{:d "M3.5,3.5 L12.5,12.5 M12.5,3.5 L3.5,12.5" :stroke "#e0847e" :w 1.65}]
   :split-edge [{:d "M2,13 L14,3" :stroke "#b8c0ca" :w 1.3}
                {:d "M8,6.1 A1.9,1.9 0 1 0 8,9.9 A1.9,1.9 0 1 0 8,6.1 Z" :fill "#95d17d" :stroke "#d3f5c4" :w 1.0}]
   :connect-edge [{:d "M3,12.5 L13,3.5" :stroke "#7cd0de" :w 1.5}
                  {:d "M3,12.5 A1.3,1.3 0 1 0 3,12.51 M13,3.5 A1.3,1.3 0 1 0 13,3.51" :fill "#ffffff" :stroke "#7cd0de" :w 1.1}]
   :disconnect-edge [{:d "M2.8,12.8 L5.8,9.8 M10.2,5.8 L13.2,2.8" :stroke "#b8c0ca" :w 1.4}
                     {:d "M6.2,6.2 L9.8,9.8 M9.8,6.2 L6.2,9.8" :stroke "#e0847e" :w 1.35}]
   :generate-mesh [{:d "M2.5,2.5 L13.5,2.5 L13.5,13.5 L2.5,13.5 Z M2.5,8 L13.5,8 M8,2.5 L8,13.5 M2.5,2.5 L13.5,13.5"
                    :stroke "#72b8e8" :w 1.1}]
   :reset-mesh [{:d "M3.2,7.2 A5,5 0 1 1 5.2,12.2 M2,4.2 L3.2,7.4 L6.4,6.4" :stroke "#ebb165" :w 1.4}]
   :mirror [{:d "M8,2 L8,14" :stroke "#72b8e8" :w 1.25}
            {:d "M2.2,8 L6,4.2 L6,11.8 Z" :fill "#557a99" :stroke "#9acaf0" :w 1.1}
            {:d "M13.8,8 L10,4.2 L10,11.8 Z" :stroke "#b8c0ca" :w 1.15}]
   :apply [{:d "M3,8.5 L6.6,12 L13.2,4.2" :stroke "#95d17d" :w 1.7}]
   :save [{:d "M3,2.5 L11.5,2.5 L13.5,4.5 L13.5,13.5 L3,13.5 Z M5.5,2.5 L5.5,6.2 L10.5,6.2 L10.5,2.5 M5.2,9.5 L11.2,9.5"
           :stroke "#72b8e8" :w 1.25}]
   :rename [{:d "M3,13 L5.8,12.4 L13,5.2 L10.8,3 L3.6,10.2 Z M9.6,4.2 L11.8,6.4" :stroke "#e6c86e" :w 1.25}]
   :use-attachment [{:d "M2,8 Q8,2.5 14,8 Q8,13.5 2,8 Z" :stroke "#7cd0de" :w 1.25}
                    {:d "M8,6.2 A1.8,1.8 0 1 0 8,9.8 A1.8,1.8 0 1 0 8,6.2 Z" :fill "#7cd0de"}]
   :move-up [{:d "M3.5,10 L8,5.2 L12.5,10" :stroke "#d2d7df" :w 1.55}]
   :move-down [{:d "M3.5,6 L8,10.8 L12.5,6" :stroke "#d2d7df" :w 1.55}]
   :ik-add [{:d "M2,12.5 L6,5.5 L10.5,9" :stroke "#e6c86e" :w 1.35}
            {:d "M11.5,2.5 L11.5,7.5 M9,5 L14,5" :stroke "#95d17d" :w 1.45}]
   :path-add [{:d "M2,12 C3.5,4 8.5,12 10.5,6" :stroke "#8cd48e" :w 1.35}
              {:d "M11.8,2.2 L11.8,7.2 M9.3,4.7 L14.3,4.7" :stroke "#95d17d" :w 1.45}]
   :settings [{:d "M8,5.2 A2.8,2.8 0 1 0 8,10.8 A2.8,2.8 0 1 0 8,5.2 Z M8,2 L8,3.8 M8,12.2 L8,14 M2,8 L3.8,8 M12.2,8 L14,8 M3.8,3.8 L5,5 M11,11 L12.2,12.2 M12.2,3.8 L11,5 M5,11 L3.8,12.2"
               :stroke "#c6ccd4" :w 1.3}]
   :path-shape [{:d "M2.5,12.5 C4.5,3 11.5,13 13.5,3.5" :stroke "#8cd48e" :w 1.35}
                {:d "M7,7.2 L9.4,7.2 L9.4,9.6 L7,9.6 Z" :fill "#e6c86e" :stroke "#e6c86e" :w 0.7}]
   :reset-physics [{:d "M3.2,7.2 A4.8,4.8 0 1 1 5.5,12 M2,4.4 L3.2,7.5 L6.2,6.5" :stroke "#82c8e8" :w 1.35}
                   {:d "M8,6 L10,8 L8,10 L6,8 Z" :fill "#e6c86e"}]
   :import-audio [{:d "M2.2,4 L6.2,4 L7.6,5.5 L13.8,5.5 L13.8,12.8 L2.2,12.8 Z" :stroke "#e6c86e" :w 1.25}
                  {:d "M8,7.2 L8,11.2 M6.2,9.4 L8,11.2 L9.8,9.4" :stroke "#cfe6f7" :w 1.15}]
   :play-audio [{:d "M4.5,3.2 L12.8,8 L4.5,12.8 Z" :fill "#73b87a" :stroke "#95d17d" :w 1.1}]
   :auto-weights [{:d "M2.5,13 L9.5,6" :stroke "#d0d5dd" :w 1.65}
                  {:d "M11.2,2 L12,4.2 L14.2,5 L12,5.8 L11.2,8 L10.4,5.8 L8.2,5 L10.4,4.2 Z"
                   :fill "#f0cf75" :stroke "#f0cf75" :w 0.6}
                  {:d "M5,2.5 L5.5,3.9 L6.9,4.4 L5.5,4.9 L5,6.3 L4.5,4.9 L3.1,4.4 L4.5,3.9 Z"
                   :fill "#95d17d" :stroke "#95d17d" :w 0.5}]
   :smooth-weights [{:d "M8,2.2 C5,6.2 3.8,8.5 3.8,10.3 A4.2,4.2 0 0 0 12.2,10.3 C12.2,8.5 11,6.2 8,2.2 Z"
                     :fill "#3a5c6b" :stroke "#7cd0de" :w 1.25}
                    {:d "M6.2,10.6 C6.5,11.7 7.5,12.3 8.6,12.2" :stroke "#c9f0f7" :w 1.1}]
   :prune-weights [{:d "M4.2,4.2 A1.8,1.8 0 1 0 4.2,7.8 A1.8,1.8 0 1 0 4.2,4.2 M4.2,9.2 A1.8,1.8 0 1 0 4.2,12.8 A1.8,1.8 0 1 0 4.2,9.2 M5.8,6.5 L13.5,12.2 M5.8,10.5 L13.5,4.8"
                    :stroke "#ebb165" :w 1.3}]
   :weld-weights [{:d "M6.5,9.5 L9.5,6.5 M4.8,11.2 L3.4,9.8 A2.5,2.5 0 0 1 3.4,6.2 L5.4,4.2 A2.5,2.5 0 0 1 9,4.2 M11.2,4.8 L12.6,6.2 A2.5,2.5 0 0 1 12.6,9.8 L10.6,11.8 A2.5,2.5 0 0 1 7,11.8"
                   :stroke "#72b8e8" :w 1.35}]
   :update-bindings [{:d "M3,7 A5,5 0 0 1 12.2,4.5 M12.2,1.8 L12.2,4.8 L9.2,4.8 M13,9 A5,5 0 0 1 3.8,11.5 M3.8,14.2 L3.8,11.2 L6.8,11.2"
                      :stroke "#95d17d" :w 1.35}]
   :bind-mesh [{:d "M2.2,12.2 L5.4,9 L8.4,12 L5.2,13.8 Z M4.2,10.2 L8.2,6.2" :fill "#4c5446" :stroke "#c5d1ab" :w 1.3}
               {:d "M11.6,2.6 L11.6,8.4 M8.7,5.5 L14.5,5.5" :stroke "#95d17d" :w 1.65}]
   :unbind-bone [{:d "M2.2,12.2 L5.4,9 L8.4,12 L5.2,13.8 Z M4.2,10.2 L8.2,6.2" :fill "#484a50" :stroke "#b8bec8" :w 1.3}
                 {:d "M8.8,5.5 L14.4,5.5" :stroke "#e0847e" :w 1.75}]
   :confirm [{:d "M3,8.5 L6.6,12 L13.2,4.2" :stroke "#ffffff" :w 1.75}]
   :cancel [{:d "M4,4 L12,12 M12,4 L4,12" :stroke "#cfd4dc" :w 1.6}]
   :copy [{:d "M5.5,2.2 L12.8,2.2 L12.8,11.2 L5.5,11.2 Z M3.2,5 L3.2,13.8 L10.2,13.8" :stroke "#cfd4dc" :w 1.25}]
   :paste [{:d "M5.2,3.5 L3,3.5 L3,13.8 L13,13.8 L13,3.5 L10.8,3.5 M5.5,1.8 L10.5,1.8 L10.5,4.8 L5.5,4.8 Z M5.5,8 L10.5,8 M5.5,10.6 L9.2,10.6"
            :stroke "#cfd4dc" :w 1.2}]
   :swap [{:d "M2.2,5.2 L13.2,5.2 M10.2,2.4 L13.2,5.2 L10.2,8 M13.8,10.8 L2.8,10.8 M5.8,8 L2.8,10.8 L5.8,13.6"
           :stroke "#7cd0de" :w 1.3}]
   :weight-pies [{:d "M8,2.2 A5.8,5.8 0 1 0 13.8,8 L8,8 Z" :fill "#5da9d9" :stroke "#82c8f5" :w 1.0}
                 {:d "M9.2,1.8 A5.8,5.8 0 0 1 14.2,6.8 L9.2,6.8 Z" :fill "#e6bf68" :stroke "#f5d78c" :w 1.0}]
   :weight-overlay [{:d "M2.5,3 L13.5,3 L13.5,13 L2.5,13 Z" :fill "#475c73" :stroke "#72b8e8" :w 1.2}
                    {:d "M2.5,13 L8,3 L13.5,13 Z" :fill "#598c68" :stroke "#95d17d" :w 1.0}]
   :weight-selected-only [{:d "M2.5,2.8 L13.5,2.8 L9.5,7.8 L9.5,13.2 L6.5,11.6 L6.5,7.8 Z"
                           :fill "#4b5563" :stroke "#e6c86e" :w 1.2}]
   :rebind-setup [{:d "M3,13 L8.8,7.2 M10.5,2.2 A3.2,3.2 0 0 0 8.2,7.8 L10.2,5.8 L11.8,7.4 L9.8,9.4 A3.2,3.2 0 0 0 13.8,5.5"
                   :stroke "#ebb165" :w 1.35}]
   :skin [{:d "M5,2.5 L2,5.5 L4.2,7.2 L5.5,5.8 L5.5,13.5 L10.5,13.5 L10.5,5.8 L11.8,7.2 L14,5.5 L11,2.5 L9.4,3.8 C8.5,4.4 7.5,4.4 6.6,3.8 Z"
           :fill "#3a5661" :stroke "#7ecbd9" :w 1.2}]
   :skin-inactive [{:d "M5,2.5 L2,5.5 L4.2,7.2 L5.5,5.8 L5.5,13.5 L10.5,13.5 L10.5,5.8 L11.8,7.2 L14,5.5 L11,2.5 L9.4,3.8 C8.5,4.4 7.5,4.4 6.6,3.8 Z"
                    :stroke "#9ca3ad" :w 1.15}]
   :skin-new [{:d "M4.5,3 L2,5.5 L3.8,7 L4.8,6 L4.8,13 L9.2,13 L9.2,8" :stroke "#7ecbd9" :w 1.2}
              {:d "M11.8,2.5 L11.8,8.5 M8.8,5.5 L14.8,5.5" :stroke "#95d17d" :w 1.6}]
   :skin-duplicate [{:d "M3,4.2 L9.5,4.2 L9.5,13.2 L3,13.2 Z" :stroke "#9ca3ad" :w 1.15}
                    {:d "M6.5,2.2 L13,2.2 L13,11.2 L6.5,11.2 Z" :fill "#3a5661" :stroke "#7ecbd9" :w 1.2}]
   :skin-compose [{:d "M8,2.2 L14,5.6 L8,9 L2,5.6 Z" :fill "#426380" :stroke "#72b8e8" :w 1.15}
                  {:d "M2.5,9.2 L8,12.2 L13.5,9.2 M2.5,11.6 L8,14.4 L13.5,11.6" :stroke "#95d17d" :w 1.2}]
   :tree-hierarchy [{:d "M3.5,2.5 L3.5,12 L7.5,12 M3.5,7.2 L7.5,7.2" :stroke "#9ca4b0" :w 1.3}
                    {:d "M2,1.8 L5.2,1.8 L5.2,4.4 L2,4.4 Z" :fill "#72b8e8" :stroke "#72b8e8" :w 0.6}
                    {:d "M7.8,5.8 L13.8,5.8 L13.8,8.6 L7.8,8.6 Z" :fill "#4a5a4e" :stroke "#95d17d" :w 1.1}
                    {:d "M7.8,10.6 L13.8,10.6 L13.8,13.4 L7.8,13.4 Z" :fill "#3a525e" :stroke "#7cd0de" :w 1.1}]
   :tree-skeleton [{:d "M8,2 C5.2,2 3.2,4 3.2,6.6 C3.2,8.4 4.2,9.8 5.5,10.5 L5.5,12.8 L10.5,12.8 L10.5,10.5 C11.8,9.8 12.8,8.4 12.8,6.6 C12.8,4 10.8,2 8,2 Z"
                    :fill "#4b525c" :stroke "#dfe4ec" :w 1.15}
                   {:d "M6.1,6.5 A1,1 0 1 0 6.1,6.51 M9.9,6.5 A1,1 0 1 0 9.9,6.51 M7.1,10.5 L7.1,12.6 M8.9,10.5 L8.9,12.6"
                    :fill "#26282c" :stroke "#26282c" :w 1.0}]
   :tree-constraints [{:d "M2.5,12 L6.5,5.2 L10.8,8.6" :stroke "#e6c86e" :w 1.35}
                      {:d "M9.5,9.5 L13.8,9.5 L13.8,13.8 L9.5,13.8 Z" :fill "#594f34" :stroke "#e6c86e" :w 1.1}
                      {:d "M10.5,2.5 L14,2.5 L14,6 L10.5,6 Z" :stroke "#72b8e8" :w 1.1}]
   :tree-draw-order [{:d "M8,2.2 L13.8,5.4 L8,8.6 L2.2,5.4 Z" :fill "#3a5661" :stroke "#7cd0de" :w 1.15}
                     {:d "M2.5,8.8 L8,11.8 L13.5,8.8 M2.5,11.4 L8,14.2 L13.5,11.4" :stroke "#aeb6c2" :w 1.2}]
   :tree-events [{:d "M2.5,2.8 L13.5,2.8 L13.5,11 L8,11 L5,13.8 L5,11 L2.5,11 Z" :fill "#4e445e" :stroke "#c2a6e8" :w 1.2}
                 {:d "M5.5,6.8 L10.5,6.8" :stroke "#e2d4f7" :w 1.1}]
   :tree-animations [{:d "M4,2.6 L13.2,8 L4,13.4 Z" :fill "#436345" :stroke "#95d17d" :w 1.25}]
   :tree-skins [{:d "M5,2.5 L2,5.5 L4.2,7.2 L5.5,5.8 L5.5,13.5 L10.5,13.5 L10.5,5.8 L11.8,7.2 L14,5.5 L11,2.5 L9.4,3.8 C8.5,4.4 7.5,4.4 6.6,3.8 Z"
                 :fill "#3a5661" :stroke "#7ecbd9" :w 1.2}]
   :tree-group [{:d "M2.2,3.5 L6.4,3.5 L7.8,5 L13.8,5 L13.8,12.8 L2.2,12.8 Z" :fill "#454a52" :stroke "#aeb6c2" :w 1.15}]
   :search [{:d "M7,2.8 A4.2,4.2 0 1 0 7,11.2 A4.2,4.2 0 1 0 7,2.8 Z M10.2,10.2 L13.8,13.8" :stroke "#9aa2ae" :w 1.4}]
   :clear [{:d "M4.5,4.5 L11.5,11.5 M11.5,4.5 L4.5,11.5" :stroke "#b8c0ca" :w 1.5}]
   :filter [{:d "M2.2,3 L13.8,3 L9.4,8.2 L9.4,13.2 L6.6,11.8 L6.6,8.2 Z" :stroke "#c4cbd4" :w 1.25}]
   :filter-active [{:d "M2.2,3 L13.8,3 L9.4,8.2 L9.4,13.2 L6.6,11.8 L6.6,8.2 Z" :fill "#73582c" :stroke "#f0b95b" :w 1.25}]
   :expand-all [{:d "M3,5 L8,2 L13,5 M3,11 L8,14 L13,11 M5,8 L11,8" :stroke "#c4cbd4" :w 1.35}]
   :collapse-all [{:d "M3,2.5 L8,5.8 L13,2.5 M3,13.5 L8,10.2 L13,13.5 M5,8 L11,8" :stroke "#c4cbd4" :w 1.35}]
   :bone-add [{:d "M2.2,12.2 L5.2,9.2 L8,12 L5,13.8 Z M4.2,10.2 L8,6.4" :fill "#4c5446" :stroke "#c5d1ab" :w 1.25}
              {:d "M11.6,2.4 L11.6,8.2 M8.7,5.3 L14.5,5.3" :stroke "#95d17d" :w 1.6}]
   :image-add [{:d "M2.2,4 L10.6,4 L10.6,13 L2.2,13 Z M3.2,11.4 L5.8,8.4 L7.8,10.6 L9.2,9.2 L10.2,11.4"
                :fill "#364b52" :stroke "#7cd0de" :w 1.15}
               {:d "M12.2,2.2 L12.2,7.6 M9.5,4.9 L14.9,4.9" :stroke "#95d17d" :w 1.55}]
   :event-add [{:d "M2.2,4.2 L10.5,4.2 L10.5,11.2 L6.6,11.2 L4.4,13.6 L4.4,11.2 L2.2,11.2 Z"
                :fill "#4e445e" :stroke "#c2a6e8" :w 1.15}
               {:d "M12.2,2.2 L12.2,7.4 M9.6,4.8 L14.8,4.8" :stroke "#95d17d" :w 1.55}]
   :animation-add [{:d "M3,4.2 L9.8,8.5 L3,12.8 Z" :fill "#436345" :stroke "#95d17d" :w 1.2}
                   {:d "M12.2,2.2 L12.2,7.4 M9.6,4.8 L14.8,4.8" :stroke "#95d17d" :w 1.55}]})

(defn icon
  "Return a fixed 16x16 vector icon container suitable for compact inspector controls."
  [kind]
  (let [layers (get icon-specs kind (:tab-properties icon-specs))
        group (Group.)]
    (doseq [{:keys [d fill stroke w]} layers]
      (let [path (doto (SVGPath.)
                   (.setContent d)
                   (.setFill (if fill (Color/web fill) Color/TRANSPARENT))
                   (.setStroke (if stroke (Color/web stroke) Color/TRANSPARENT))
                   (.setStrokeWidth (double (or w 1.25)))
                   (.setStrokeLineCap StrokeLineCap/ROUND)
                   (.setStrokeLineJoin StrokeLineJoin/ROUND))]
        (.add (.getChildren group) path)))
    (doto (StackPane. (into-array Node [group]))
      (.setMinSize 16.0 16.0)
      (.setPrefSize 16.0 16.0)
      (.setMaxSize 16.0 16.0)
      (.setMouseTransparent true)
      (ui/add-style! "inspector-icon"))))

(defn icon-button!
  "Convert a ButtonBase into a compact Spine-style graphic-only icon button,
  retaining its original label as tooltip and accessible text."
  [^ButtonBase control kind]
  (let [title (or (coll/not-empty (.getText control)) (.getAccessibleText control) (name kind))]
    (when-not (.getTooltip control)
      (.setTooltip control (Tooltip. title)))
    (.setAccessibleText control title)
    (.setFocusTraversable control false)
    (.setText control "")
    (.setContentDisplay control ContentDisplay/GRAPHIC_ONLY)
    (.setGraphic control (icon kind))
    (when-not (.contains (.getStyleClass control) "inspector-icon-button")
      (.add (.getStyleClass control) "inspector-icon-button"))
    control))

(defn icon-action!
  "Enhance a ButtonBase with a compact vector icon beside its text label."
  [^ButtonBase control kind]
  (let [title (or (coll/not-empty (.getText control)) (.getAccessibleText control) (name kind))]
    (when-not (.getTooltip control)
      (.setTooltip control (Tooltip. title)))
    (.setAccessibleText control title)
    (.setFocusTraversable control false)
    (.setContentDisplay control ContentDisplay/LEFT)
    (.setGraphicTextGap control 5.0)
    (.setGraphic control (icon kind))
    (when-not (.contains (.getStyleClass control) "inspector-icon-action")
      (.add (.getStyleClass control) "inspector-icon-action"))
    control))

(defn icon-group
  "Wrap icon controls in a dark recessed Spine toolbar capsule."
  [nodes]
  (let [box (doto (HBox. 2.0)
              (.setAlignment Pos/CENTER_LEFT)
              (.setMaxWidth Region/USE_PREF_SIZE))]
    (ui/add-style! box "inspector-icon-group")
    (.addAll (.getChildren box) ^java.util.Collection nodes)
    box))

(defn card-block
  "Group related controls inside a subtle recessed inspector card."
  [nodes]
  (let [box (doto (VBox. 5.0)
              (.setMinWidth 0.0))]
    (ui/add-style! box "inspector-card-block")
    (.addAll (.getChildren box) ^java.util.Collection nodes)
    box))

(defn entity-header
  "Build a Spine-style entity header strip with icon, name control, and optional trailing icon actions."
  [icon-kind controls]
  (let [row (doto (HBox. 6.0)
              (.setAlignment Pos/CENTER_LEFT)
              (.setMinWidth 0.0))]
    (ui/add-style! row "inspector-entity-header")
    (.add (.getChildren row) (icon icon-kind))
    (.addAll (.getChildren row) ^java.util.Collection controls)
    (when-let [primary (first controls)]
      (when (instance? Region primary)
        (.setMinWidth ^Region primary 0.0)
        (.setMaxWidth ^Region primary Double/MAX_VALUE)
        (HBox/setHgrow primary Priority/ALWAYS)))
    row))

(defn section [{:keys [state scope tr]} id expanded nodes]
  (let [path [:property-sections scope id]
        expanded (get-in (when state @state) path expanded)
        content (doto (VBox. 5.0)
                  (.setId (str "skeletal-properties-" id "-content"))
                  (.setPadding (Insets. 6.0 6.0 8.0 6.0))
                  (.setVisible expanded)
                  (.setManaged expanded))
        title (tr id)
        heading (doto (Button. title)
                  (.setId (str "skeletal-properties-" id))
                  (.setAccessibleText title)
                  (.setContentDisplay ContentDisplay/LEFT)
                  (.setGraphicTextGap 5.0)
                  (.setGraphic (icon (if expanded :chevron-down :chevron-right)))
                  (-> .getStyleClass (.add "inspector-section-heading"))
                  (.setMaxWidth Double/MAX_VALUE)
                  (.setFocusTraversable false))]
    (.addAll (.getChildren content) ^java.util.Collection nodes)
    (.setOnAction heading
                  (ui/event-handler _
                    (let [expanded (not (.isManaged content))]
                      (.setVisible content expanded)
                      (.setManaged content expanded)
                      (.setGraphic heading (icon (if expanded :chevron-down :chevron-right)))
                      (when state (swap! state assoc-in path expanded)))))
    (let [box (doto (VBox. 0.0)
                (.setId (str "skeletal-properties-" id "-section"))
                (ui/add-style! "inspector-section"))]
      (.add (.getChildren box) heading)
      (.add (.getChildren box) content)
      box)))

(defn translate-choice! [^ComboBox choice tr labels]
  (.setConverter choice
                 (proxy [StringConverter] []
                   (toString [value] (if-let [key (get labels value)] (tr key) (str value)))
                   (fromString [text] text)))
  choice)

(defn fit-choice-text! [^ComboBox choice]
  (let [display-text (fn display-text [value]
                       (if-some [converter (.getConverter choice)]
                         (.toString ^StringConverter converter value)
                         (str value)))
        cell (proxy [ListCell] []
               (updateItem [item blank]
                 (proxy-super updateItem ^Object item (boolean blank))
                 (.setText ^ListCell this (if blank "" (display-text item)))))
        measure (Text.)
        resize (fn resize-choice []
                 (.setFont measure (.getFont cell))
                 (let [width (+ 52.0 (reduce (fn [width value]
                                               (.setText measure (display-text value))
                                               (max width (.getWidth (.getLayoutBounds measure))))
                                             0.0 (conj (vec (.getItems choice)) (.getValue choice))))]
                   (.setMinWidth choice (if (.get (.getProperties choice) ::flex-width) 0.0 width))
                   (.setPrefWidth choice width)
                   (.setMaxWidth choice Double/MAX_VALUE)
                   (when (instance? ComboBoxListViewSkin (.getSkin choice))
                     (let [^Region popup (.getPopupContent ^ComboBoxListViewSkin (.getSkin choice))]
                       (.setMinWidth popup width)
                       (.setPrefWidth popup (max width (.getWidth choice)))))))
        listener (reify InvalidationListener
                   (invalidated [_ _] (resize)))]
    (.setButtonCell choice cell)
    (doseq [observable [(.valueProperty choice) (.converterProperty choice)
                        (.fontProperty cell) (.skinProperty choice) (.showingProperty choice)]]
      (.addListener ^javafx.beans.Observable observable listener))
    (.addListener (.getItems choice) listener)
    (.addListener (.itemsProperty choice)
                  (reify ChangeListener
                    (changed [_ _ before after]
                      (.removeListener ^javafx.collections.ObservableList before listener)
                      (.addListener ^javafx.collections.ObservableList after listener)
                      (resize))))
    (resize)
    choice))

(defn field-row [title controls]
  (let [label (doto (Label. title)
                (.setMinWidth 58.0) (.setPrefWidth 74.0) (.setMaxWidth 96.0) (.setWrapText true)
                (ui/add-style! "inspector-field-label"))
        row (doto (HBox. 6.0) (.setAlignment Pos/CENTER_LEFT))]
    (.add (.getStyleClass row) "inspector-field-row")
    (when (pos? (count title)) (.add (.getChildren row) label))
    (.addAll (.getChildren row) ^java.util.Collection controls)
    (when-let [control (first controls)]
      (when (instance? ComboBox control)
        (.put (.getProperties ^ComboBox control) ::flex-width true))
      (when (and (instance? Region control)
                 (not (and (.contains (.getStyleClass ^Node control) "inspector-icon-group")
                           (not (.contains (.getStyleClass ^Node control) "inspector-action-strip")))))
        (.setMinWidth ^Region control 0.0)
        (.setMaxWidth ^Region control Double/MAX_VALUE)
        (HBox/setHgrow control Priority/ALWAYS)))
    row))

(defn key-button! [^Button button recorded delete-button]
  (let [diamond (doto (SVGPath.)
                  (.setContent "M6,0.5 L11.5,6 L6,11.5 L0.5,6 Z")
                  (.setStroke (Color/web (if recorded "#7ac2f5" "#aeb5bf")))
                  (.setStrokeWidth 1.45)
                  (.setFill (if recorded (Color/web "#5da9e0") Color/TRANSPARENT)))
        holder (doto (StackPane. (into-array Node [diamond]))
                 (.setMinSize 14.0 14.0)
                 (.setPrefSize 14.0 14.0)
                 (.setMaxSize 14.0 14.0)
                 (.setMouseTransparent true))
        title (or (coll/not-empty (.getText button)) (.getAccessibleText button))]
    (.setText button "")
    (.setContentDisplay button ContentDisplay/GRAPHIC_ONLY)
    (.setGraphic button holder)
    (.setTooltip button (Tooltip. title))
    (.setAccessibleText button title)
    (when-not (.contains (.getStyleClass button) "inspector-key")
      (.add (.getStyleClass button) "inspector-key"))
    (if recorded
      (when-not (.contains (.getStyleClass button) "inspector-key-recorded")
        (.add (.getStyleClass button) "inspector-key-recorded"))
      (.remove (.getStyleClass button) "inspector-key-recorded"))
    (.put (.getProperties button) :recorded (boolean recorded))
    (when delete-button
      (let [item (MenuItem. (.getText ^Button delete-button))
            menu (ContextMenu.)]
        (.setOnAction item (ui/event-handler _ (.fire ^Button delete-button)))
        (.add (.getItems menu) item)
        (.setContextMenu button menu)
        (.setVisible ^Node delete-button false)
        (.setManaged ^Node delete-button false)))
    button))

(defn- axis-style-class [axis]
  (case axis
    "X" "inspector-axis-x"
    "Y" "inspector-axis-y"
    ("W" "宽") "inspector-axis-w"
    ("H" "高") "inspector-axis-h"
    nil))

(defn axis-fields [fields]
  (let [row (doto (HBox. 5.0) (.setMinWidth 0.0))]
    (doseq [[axis ^Region control] fields]
      (let [label (doto (Label. axis)
                    (.setMinWidth Region/USE_PREF_SIZE)
                    (ui/add-style! "inspector-axis-tag"))
            pair (doto (HBox. 4.0) (.setMinWidth 0.0) (.setAlignment Pos/CENTER_LEFT))]
        (when-let [accent (axis-style-class axis)]
          (ui/add-style! label accent))
        (.add (.getStyleClass control) "inspector-axis-number")
        (.setMinWidth control 0.0) (.setPrefWidth control 54.0) (.setMaxWidth control Double/MAX_VALUE)
        (HBox/setHgrow control Priority/ALWAYS)
        (HBox/setHgrow pair Priority/ALWAYS)
        (.add (.getChildren pair) label)
        (.add (.getChildren pair) control)
        (.add (.getChildren row) pair)))
    row))

(defn action-grid
  "Arrange tool actions as an equal-width recessed Spine icon toolbar strip."
  [buttons]
  (let [strip (doto (HBox. 2.0)
                (.setAlignment Pos/CENTER_LEFT)
                (.setMinWidth 0.0)
                (.setMaxWidth Double/MAX_VALUE))]
    (ui/add-style! strip "inspector-icon-group")
    (ui/add-style! strip "inspector-action-strip")
    (doseq [^Button button buttons]
      (.setMinWidth button 0.0)
      (.setMaxWidth button Double/MAX_VALUE)
      (HBox/setHgrow button Priority/ALWAYS)
      (when-not (.contains (.getStyleClass button) "inspector-tool-action")
        (.add (.getStyleClass button) "inspector-tool-action"))
      (.add (.getChildren strip) button))
    strip))
