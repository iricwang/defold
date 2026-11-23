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

(ns integration.gui-rect-test
  (:require [clojure.test :refer [deftest is]]
            [dynamo.graph :as g]
            [editor.app-view :as app-view]
            [editor.gui-layout :as layout]
            [editor.gui-rect :as rect]
            [integration.test-util :as test-util]
            [util.coll :as coll]))

;; Editing presets must use real graph properties, serialize native rectangle
;; fields, resize children with their parent, and leave unrelated legacy nodes alone.
(deftest native-rect-graph-test
  (test-util/with-loaded-project
    (let [scene (test-util/resource-node project "/logic/main.gui")
          ids (g/node-value scene :node-ids)
          parent (ids "atlas_node")
          child (ids "atlas_child")
          legacy (ids "left")
          legacy-pose (g/node-value legacy :pose)]
      (test-util/prop! parent :size-mode :size-mode-manual)
      (test-util/prop! parent :manual-size [200.0 100.0 0.0])
      (test-util/prop! child :size-mode :size-mode-manual)
      (test-util/prop! child :manual-size [160.0 70.0 0.0])
      (test-util/prop! child :position [10.0 5.0 0.0])
      (layout/commit! (layout/rect-preset-changes child (last rect/presets) false false (g/make-evaluation-context)) "Rect preset")
      (is (= [160.0 70.0 0.0] (g/node-value child :rect-size)))
      (is (= [10.0 5.0 0.0] (g/node-value child :rect-position)))
      (test-util/prop! parent :manual-size [400.0 200.0 0.0])
      (is (= [360.0 170.0 0.0] (g/node-value child :rect-size)))
      (is (= legacy-pose (g/node-value legacy :pose)))
      (let [saved (g/node-value scene :save-value)
            node (coll/first-where #(= "atlas_child" (:id %)) (:nodes saved))]
        (is (true? (:rect-transform node)))
        (is (= [1.0 1.0 0.0 0.0] (:rect-anchor-max node)))
        (is (= [160.0 70.0 0.0 0.0] (:size node))))
      (doseq [preset rect/presets
              shift [false true]
              alt [false true]]
        (let [before (g/node-value child :rect-geometry)
              old-pivot (g/node-value child :pivot)]
          (layout/commit! (layout/rect-preset-changes child preset shift alt (g/make-evaluation-context)) "Rect preset")
          (is (= (:anchor-min preset) (g/node-value child :rect-anchor-min)))
          (is (= (:anchor-max preset) (g/node-value child :rect-anchor-max)))
          (when-not (or shift alt)
            (is (= before (g/node-value child :rect-geometry))))
          (when-not shift (is (= old-pivot (g/node-value child :pivot))))
          (when shift (is (= (:pivot preset) (layout/pivot-points (g/node-value child :pivot))))))))))

;; Editing an embedded sprite component in a .go scene via the Rect tool switches
;; auto size to manual, updates size and position while keeping the opposite edge fixed,
;; and reverts cleanly in a single undo step.
(deftest scene-sprite-rect-tool-test
  (test-util/with-loaded-project
    (let [go-node (test-util/resource-node project "/logic/atlas_sprite.go")
          sprite-comp (first (g/node-value go-node :nodes))
          sprite-src (g/node-value sprite-comp :embedded-resource-id)
          [_ view] (test-util/open-scene-view! project app-view "/logic/atlas_sprite.go" 400 400)]
      (test-util/prop! sprite-comp :position [-164.0 125.0 -52.0])
      (test-util/prop! sprite-src :size-mode :size-mode-manual)
      (test-util/prop! sprite-src :manual-size [30.0 250.0 0.0])
      (test-util/prop! sprite-src :slice9 [4.0 6.0 4.0 6.0])
      (g/transact {:undoable false} (g/set-property app-view :active-tool :gui-rect))
      (app-view/select! app-view [sprite-comp])
      (let [data (#'layout/selection-data view go-node app-view)]
        (is (= :sprite (:target-kind data)))
        (is (= [30.0 250.0 0.0] (:size data)))
        (is (= [0.5 0.5] (:geom-pivot data)))
        (is (= 4 (count (:slice9-lines data))))
        (let [{:keys [size delta]} (layout/resize-rect-geometry (:geom-pivot data) (:tool-pivot data) (:size data) [0 1] [0.0 50.0] false false)
              next-pos (mapv + (:position data) (layout/local-delta->parent (:rotation data) (:scale data) delta))]
          (layout/commit! [[sprite-comp :manual-size size]
                           [sprite-comp :position next-pos]]
                          "Edit Rect")
          (is (= [30.0 300.0 0.0] (g/node-value sprite-src :size)))
          (is (= [-164.0 150.0 -52.0] (g/node-value sprite-comp :position)))
          (is (= [4.0 6.0 4.0 6.0] (g/node-value sprite-src :slice9)))
          (g/undo! :undo/global)
          (is (= [30.0 250.0 0.0] (g/node-value sprite-src :size)))
          (is (= [-164.0 125.0 -52.0] (g/node-value sprite-comp :position)))
          ;; Auto size-mode also switches to manual when resizing via the Rect tool.
          (test-util/prop! sprite-src :size-mode :size-mode-auto)
          (let [auto-data (#'layout/selection-data view go-node app-view)
                [aw ah _] (:size auto-data)
                {:keys [size delta]} (layout/resize-rect-geometry (:geom-pivot auto-data) (:tool-pivot auto-data) (:size auto-data) [0 1] [0.0 20.0] false false)
                next-pos (mapv + (:position auto-data) (layout/local-delta->parent (:rotation auto-data) (:scale auto-data) delta))]
            (is (= :sprite (:target-kind auto-data)))
            (layout/commit! [[sprite-comp :size-mode :size-mode-manual]
                             [sprite-comp :manual-size size]
                             [sprite-comp :position next-pos]]
                            "Edit Rect")
            (is (= :size-mode-manual (g/node-value sprite-src :size-mode)))
            (is (= [aw (+ (double ah) 20.0) 0.0] (g/node-value sprite-src :size)))
            (is (= [-164.0 135.0 -52.0] (g/node-value sprite-comp :position)))))))))
