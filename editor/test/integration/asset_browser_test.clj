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

(ns integration.asset-browser-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer :all]
            [dynamo.graph :as g]
            [editor.asset-browser :as asset-browser]
            [editor.defold-project :as project]
            [editor.dialogs :as dialogs]
            [editor.fs :as fs]
            [editor.gl :as gl]
            [editor.prefs :as prefs]
            [editor.protobuf :as protobuf]
            [editor.resource :as resource]
            [editor.resource-node :as resource-node]
            [editor.resource-watch :as resource-watch]
            [editor.ui :as ui]
            [editor.workspace :as workspace]
            [integration.test-util :as test-util]
            [support.test-support :refer [with-clean-system]]))

(deftest workspace-tree
  (testing "The file system can be retrieved as a tree"
    (test-util/with-loaded-project
      (let [root (g/node-value workspace :resource-tree)]
        (is (= (resource/proj-path root) "/"))))))

(when (gl/supported?)
  (deftest asset-browser-search
    (testing "Searching for a resource produces a hit and renders a preview"
      (let [queries ["**/atlas.atlas" "**/env.cubemap"
                     "**/atlas.sprite" "**/atlas_sprite.go" "**/atlas_sprite.collection"]]
        (test-util/with-loaded-project
          (doseq [query queries
                  :let [results (project/find-resources project query)]]
            (is (= 1 (count results)))
            (let [resource-node (get (first results) 1)
                  resource (resource-node/resource resource-node)
                  resource-type (resource/resource-type resource)
                  view-type (first (:view-types resource-type))
                  make-preview-fn (:make-preview-fn view-type)
                  view-opts (assoc ((:id view-type) (:view-opts resource-type))
                              :app-view app-view
                              :project project)
                  preview (make-preview-fn resource-node view-opts 128 128)]
              (try
                (let [image (g/node-value preview :frame)]
                  (is (some? image)))
                (finally
                  (when-some [dispose-preview-fn (:dispose-preview-fn view-type)]
                    (dispose-preview-fn preview))
                  (g/transact {:undoable false} (g/delete-node preview)))))))))))

(deftest allow-resource-move
  (test-util/with-loaded-project
    (let [root-dir (workspace/project-directory workspace)
          make-file (fn [proj-path]
                      (io/file root-dir proj-path))
          make-dir-resource (fn [proj-path opts]
                              (test-util/make-fake-file-resource workspace (.getPath root-dir) (make-file proj-path) nil opts))]

      (testing "Returns false for readonly destination"
        (let [readonly-dir (make-dir-resource "readonly" {:read-only? true})]
          (is (false? (asset-browser/allow-resource-move? readonly-dir [])))
          (is (false? (asset-browser/allow-resource-move? readonly-dir [(make-file "a.txt")])))))

      (testing "Returns false if destination is below source"
        (let [src-path "player"
              dst-path "player/scripts"
              src-dir (make-file src-path)
              dst-dir (make-dir-resource dst-path {})]
          (is (false? (asset-browser/allow-resource-move? dst-dir [src-dir])))))

      (testing "Returns false if destination is the same as the source"
        (let [dir-path "player/scripts"]
          (is (false? (asset-browser/allow-resource-move? (make-dir-resource dir-path {})
                                                          [(make-file dir-path)]))))
        (let [dir-path "player"
              file-path "player/player.go"]
          (is (false? (asset-browser/allow-resource-move? (make-dir-resource dir-path {})
                                                          [(make-file file-path)])))))

      (testing "Returns false for move to reserved project path"
        (let [root-resource (make-dir-resource "" {})]
          (doseq [reserved-dir-name resource-watch/reserved-proj-paths]
            (let [fake-source-dir (str "subdir" reserved-dir-name)]
              (is (not (asset-browser/allow-resource-move? root-resource [(make-file fake-source-dir)])))))))

      (testing "Returns true for writable destination"
        (is (true? (asset-browser/allow-resource-move? (make-dir-resource "dest" {})
                                                       [(make-file "a.txt")
                                                        (make-file "b.txt")]))))

      (testing "Returns true for conflicting files"
        (is (true? (asset-browser/allow-resource-move? (make-dir-resource "dest" {})
                                                       [(make-file "a.txt")
                                                        (make-file "readonly/a.txt")])))))))

(deftest paste
  (with-clean-system
    (let [workspace (test-util/setup-scratch-workspace!)
          root-dir (workspace/project-directory workspace)
          make-file (partial io/file root-dir)
          make-dir-resource (fn [path opts] (test-util/make-fake-file-resource workspace (.getPath root-dir) (make-file path) nil (merge opts {:source-type :folder})))
          root-resource (make-dir-resource "" {})
          writable-dir-1 (make-dir-resource "writable-dir-1" {})
          writable-dir-2 (make-dir-resource "writable-dir-2" {})
          read-only-dir-1 (make-dir-resource "read-only-dir-1" {:read-only? true})
          read-only-dir-2 (make-dir-resource "read-only-dir-2" {:read-only? true})]
      (doseq [reserved-dir-name resource-watch/reserved-proj-paths]
        (fs/create-directories! (make-file (str "subdir" reserved-dir-name))))
      (workspace/resource-sync! workspace [])
      (testing "paste?"
        (are [files-on-clipboard? target-resources expected] (= expected (asset-browser/paste? files-on-clipboard? target-resources))
          false nil false
          false [writable-dir-1] false
          false [writable-dir-1 writable-dir-2] false
          false [read-only-dir-1] false
          false [read-only-dir-1 read-only-dir-2] false
          false [writable-dir-1 read-only-dir-1] false

          true nil false
          true [writable-dir-1] true
          true [writable-dir-1 writable-dir-2] false
          true [read-only-dir-1] false
          true [read-only-dir-1 read-only-dir-2] false
          true [writable-dir-1 read-only-dir-1] false))
      (testing "paste!"
        (are [target-resource src-files expected]
          (let [alerted (atom false)
                message (atom "")]
            (with-redefs [dialogs/make-info-dialog (fn [_localization props]
                                                     (reset! alerted true)
                                                     (reset! message (:content props)))]
              (asset-browser/paste! workspace target-resource src-files (constantly nil) test-util/localization)
              (= expected (not (or @alerted (= "dialog.asset-paste-reserved.content" (:k @message)))))))

          root-resource [(make-file "car/car.script")] true

          root-resource [(make-file "subdir/builtins")] false
          root-resource [(make-file "subdir/build")] false
          root-resource [(make-file "subdir/.internal")] false
          root-resource [(make-file "subdir/.git")] false)))))

(deftest rename
  (test-util/with-loaded-project
    (let [root-dir (workspace/project-directory workspace)
          make-file (partial io/file root-dir)
          make-dir-resource (fn [path opts] (test-util/make-fake-file-resource workspace (.getPath root-dir) (make-file path) nil (merge opts {:source-type :folder})))
          make-file-resource (fn [path opts] (test-util/make-fake-file-resource workspace (.getPath root-dir) (make-file path) nil (merge opts {:source-type :file})))
          root-resource (make-dir-resource "" {})
          file-1 (make-file-resource "file-1.txt" {})
          file-2 (make-file-resource "file-2.abc" {})
          fixed-1 (make-file-resource "game.project" {})]
      (testing "rename?"
        (are [resources expected] (= expected (asset-browser/rename? resources))
          nil false
          [file-1] true
          [file-1 file-2] false
          [fixed-1] false))
      (testing "validate-rename"
        (are [parent-path new-name expected] (= expected (nil? (asset-browser/validate-new-resource-name root-dir parent-path new-name)))

          "" "fine" true
          "" "game.project" true

          "" "builtins" false
          "" "build" false
          "" ".internal" false
          "" ".git" false

          "subdir" "builtins" true
          "subdir" "build" true
          "subdir" ".internal" true
          "subdir" ".git" true)))))

(deftest delete
  (test-util/with-loaded-project
    (let [root-dir (workspace/project-directory workspace)
          make-file (partial io/file root-dir)
          make-dir-resource (fn [path opts] (test-util/make-fake-file-resource workspace (.getPath root-dir) (make-file path) nil (merge opts {:source-type :folder})))
          make-file-resource (fn [path opts] (test-util/make-fake-file-resource workspace (.getPath root-dir) (make-file path) nil (merge opts {:source-type :file})))
          writable-dir-resource (make-dir-resource "writable-dir-resource" {})
          writable-file-resource (make-dir-resource "writable-file-resource" {})
          read-only-dir-resource (make-dir-resource "read-only-dir-resource-1" {:read-only? true})
          read-only-file-resource (make-file-resource "read-only-file-resource" {:read-only? true})
          fixed-file-resource (make-file-resource "game.project" {})
          root-resource (make-dir-resource "" {})
          fs-builtins-resource (make-dir-resource "builtins" {})]
      (testing "delete?"
        (are [resources expected] (= expected (boolean (asset-browser/delete? resources)))
          nil false
          [writable-file-resource] true
          [read-only-file-resource] false
          [writable-dir-resource] true
          [writable-file-resource] true
          [writable-file-resource read-only-dir-resource] true
          [writable-file-resource writable-dir-resource] true
          [fixed-file-resource] false
          [fs-builtins-resource] true))))) ; this should never appear in the asset browser, but if we decide it should - it will be deletable

(deftest new-folder
  (test-util/with-loaded-project
    (let [root-dir (workspace/project-directory workspace)
          make-file (partial io/file root-dir)
          make-dir-resource (fn [path opts] (test-util/make-fake-file-resource workspace (.getPath root-dir) (make-file path) nil (merge opts {:source-type :folder})))
          make-file-resource (fn [path opts] (test-util/make-fake-file-resource workspace (.getPath root-dir) (make-file path) nil (merge opts {:source-type :file})))
          root-resource (make-dir-resource "" {})
          writable-dir (make-dir-resource "writable-dir" {})
          read-only-dir (make-dir-resource "read-only-dir-1" {:read-only? true})
          fs-builtins-resource (make-dir-resource "builtins" {})]
      (testing "new-folder?"
        (are [resources expected] (= expected (boolean (asset-browser/new-folder? resources)))
          nil false
          [root-resource] true
          [writable-dir] true
          [read-only-dir] false
          [writable-dir read-only-dir] false
          [fs-builtins-resource] true)) ; this should never appear in the asset browser, but if we decide it should - it will be possible to create dirs in it

      (testing "validate-new-folder-name"
        (are [parent-path new-name expected] (= expected (nil? (asset-browser/validate-new-folder-name root-dir parent-path new-name)))
          "" "my-folder" true

          "" "builtins" false
          "" "build" false
          "" ".internal" false
          "" ".git" false

          "subdir" "builtins" true
          "subdir" "build" true
          "subdir" ".internal" true
          "subdir" ".git" true)))))

(deftest drop-move
  (with-clean-system
    (let [workspace (test-util/setup-scratch-workspace!)
          root-dir (workspace/project-directory workspace)
          make-file (partial io/file root-dir)
          resource-map (g/raw-property-value (g/now) workspace :resource-map)]
      (testing "drag-moving game.project becomes copy"
        ;; moving /game.project and /car/car.script into the /collection directory
        (let [moved (asset-browser/drop-files! workspace [[(io/as-file (resource-map "/game.project")) (make-file "collection/game.project")]
                                                          [(io/as-file (resource-map "/car/car.script")) (make-file "collection/car.script")]]
                                               :move)]
          (workspace/resource-sync! workspace moved)
          (let [resource-map (g/raw-property-value (g/now) workspace :resource-map)]
            (is (some? (resource-map "/game.project")))
            (is (some? (resource-map "/collection/game.project")))
            (is (not (some? (resource-map "/car/car.script"))))
            (is (some? (resource-map "/collection/car.script")))))))))

(deftest replace-template-name
  (are [name]
    (= name
       (->> name
            (workspace/replace-template-name "string_value: \"{{NAME}}\"")
            (protobuf/str->pb com.defold.editor.test.TestDdf$DefaultValue)
            (.getStringValue)))

    "single-quoted: 'text in quotes'"
    "double-quoted: \"text in quotes\""
    "slash: /"
    "backslash: \\"
    "newline: \n"
    "carriage-return: \r"
    "unicode: \u3042"))

;; Verifies the Assets pane toggleable type filter and fuzzy name search flow:
;; default hidden filter UI, listing all assets of a selected type/group when name
;; is empty, fuzzy path matching when text is entered, and clean toggle-off restore.
(deftest asset-browser-type-filter-and-fuzzy-search-test
  (test-util/with-loaded-project
    (let [resource-tree (g/node-value workspace :resource-tree)
          project-files (asset-browser/collect-file-resources resource-tree false)
          all-with-deps (asset-browser/collect-file-resources resource-tree true)
          type-opts (asset-browser/available-type-options project-files @test-util/localization)]
      (is (pos? (count project-files)))
      (is (> (count all-with-deps) (count project-files)))
      (is (= :all (:id (first type-opts))))
      (is (= :all-flat (:id (second type-opts))))
      (is (some #(= :group/spine (:id %)) type-opts))
      (is (some #(= [:ext "script"] (:id %)) type-opts))
      ;; Custom extension parsing supports single/multiple suffixes, leading dots, and '*' wildcards
      (is (= :all (asset-browser/parse-custom-type-input "  " type-opts)))
      (is (= [:custom-exts ["spinejson" "spinemodel" "skel"]]
             (asset-browser/parse-custom-type-input ".spinejson, *.spinemodel skel" type-opts)))
      (is (= [:custom-exts ["spine*"]]
             (asset-browser/parse-custom-type-input "spine*" type-opts)))
      ;; Custom multi-extension filter lists all matching extensions when query is empty
      (let [{custom-res :resources}
            (asset-browser/filter-resources project-files [:custom-exts ["atlas" "script"]] "")]
        (is (some #(= "atlas" (resource/ext %)) custom-res))
        (is (some #(= "script" (resource/ext %)) custom-res))
        (is (every? #(contains? #{"atlas" "script"} (resource/ext %)) custom-res)))
      ;; Wildcard suffix filter (*script) matches script/gui_script/etc.
      (let [{wc-res :resources}
            (asset-browser/filter-resources project-files [:custom-exts ["*script"]] "")]
        (is (pos? (count wc-res)))
        (is (every? #(clojure.string/ends-with? (clojure.string/lower-case (resource/ext %)) "script") wc-res)))
      ;; Empty query with a specific type lists ALL resources of that extension in natural order
      (let [{script-res :resources script-matches :matches}
            (asset-browser/filter-resources project-files [:ext "script"] "")]
        (is (pos? (count script-res)))
        (is (every? #(= "script" (resource/ext %)) script-res))
        (is (empty? script-matches)))
      ;; Group filter (:group/scripts) matches .script/.gui_script/.lua etc.
      (let [{group-res :resources}
            (asset-browser/filter-resources project-files :group/scripts "")]
        (is (pos? (count group-res)))
        (is (every? #(contains? #{"script" "gui_script" "render_script" "editor_script" "lua"}
                                (clojure.string/lower-case (resource/ext %)))
                    group-res)))
      ;; Non-empty query runs fuzzy matching and populates matching-indices
      (let [{fuzzy-res :resources fuzzy-matches :matches}
            (asset-browser/filter-resources project-files :all "atl")]
        (is (pos? (count fuzzy-res)))
        (is (some #(clojure.string/includes? (resource/proj-path %) "atlas") fuzzy-res))
        (is (some? (get fuzzy-matches (resource/proj-path (first fuzzy-res))))))
      ;; UI toggle integration inside TitledPane/AnchorPane mirrors editor.fxml structure
      (ui/run-now
        (let [tree-view (javafx.scene.control.TreeView.)
              content-anchor (javafx.scene.layout.AnchorPane. (into-array javafx.scene.Node [tree-view]))
              titled-pane (doto (javafx.scene.control.TitledPane. "Assets" content-anchor)
                            (.setId "assets-pane"))
              host-anchor (javafx.scene.layout.AnchorPane. (into-array javafx.scene.Node [titled-pane]))
              _scene (javafx.scene.Scene. host-anchor 300.0 500.0)
              _ (do (.applyCss host-anchor) (.layout host-anchor))
              prefs (test-util/make-test-prefs)
              ab (asset-browser/make-asset-browser workspace tree-view prefs test-util/localization)
              _ (g/node-value ab :tree-view)
              _ (do (.applyCss host-anchor) (.layout host-anchor))
              ^javafx.scene.control.ToggleButton toggle-btn (.lookup host-anchor "#assets-filter-toggle")
              ^javafx.scene.layout.VBox filter-bar (.lookup content-anchor "#assets-filter-bar")
              ^javafx.scene.control.ComboBox type-combo (.lookup content-anchor "#assets-filter-type")
              ^javafx.scene.control.TextField search-field (.lookup content-anchor "#assets-filter-text")]
          (is (some? toggle-btn))
          (is (some? filter-bar))
          ;; Search UI is NOT permanently visible by default
          (is (false? (.isVisible filter-bar)))
          (is (false? (.isManaged filter-bar)))
          ;; Toggle ON -> filter bar becomes visible
          (.fire toggle-btn)
          (is (true? (.isVisible filter-bar)))
          (is (true? (.isManaged filter-bar)))
          ;; Pick [:ext "script"] with empty text -> lists all .script assets flat
          (let [script-opt (first (filter #(= [:ext "script"] (:id %)) (.getItems type-combo)))]
            (is (some? script-opt))
            (.setValue type-combo script-opt)
            (.fireEvent type-combo (javafx.event.ActionEvent.))
            (let [items (mapv #(.getValue ^javafx.scene.control.TreeItem %) (.getChildren (.getRoot tree-view)))]
              (is (pos? (count items)))
              (is (every? #(= "script" (resource/ext %)) items))))
          ;; Enter fuzzy query -> ranks best fuzzy match (/car/car.script) first within .script type
          (.setText search-field "car")
          (let [items (mapv #(.getValue ^javafx.scene.control.TreeItem %) (.getChildren (.getRoot tree-view)))]
            (is (pos? (count items)))
            (is (= "/car/car.script" (resource/proj-path (first items))))
            (is (every? #(= "script" (resource/ext %)) items)))
          ;; Type custom suffix directly into editable type ComboBox with empty search text
          (.setText search-field "")
          (.setText (.getEditor type-combo) ".atlas, .collection")
          (let [items (mapv #(.getValue ^javafx.scene.control.TreeItem %) (.getChildren (.getRoot tree-view)))]
            (is (some #(= "atlas" (resource/ext %)) items))
            (is (some #(= "collection" (resource/ext %)) items))
            (is (every? #(contains? #{"atlas" "collection"} (resource/ext %)) items)))
          ;; Toggle OFF -> hides bar and restores standard folder tree
          (.fire toggle-btn)
          (is (false? (.isVisible filter-bar)))
          (is (false? (.isManaged filter-bar)))
          (let [root-children (mapv #(.getValue ^javafx.scene.control.TreeItem %) (.getChildren (.getRoot tree-view)))]
            (is (some #(and (resource/resource? %) (= "/" (resource/proj-path %))) root-children))))))))
