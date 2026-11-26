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

(ns editor.asset-browser
  (:require [cljfx.api :as fx]
            [cljfx.fx.h-box :as fx.h-box]
            [cljfx.fx.tree-cell :as fx.tree-cell]
            [cljfx.fx.tree-view :as fx.tree-view]
            [clojure.java.io :as io]
            [clojure.string :as string]
            [dynamo.graph :as g]
            [editor.app-view :as app-view]
            [editor.dialogs :as dialogs]
            [editor.disk-availability :as disk-availability]
            [editor.error-reporting :as error-reporting]
            [editor.fs :as fs]
            [editor.handler :as handler]
            [editor.icons :as icons]
            [editor.localization :as localization]
            [editor.menu-items :as menu-items]
            [editor.notifications :as notifications]
            [editor.prefs :as prefs]
            [editor.resource :as resource]
            [editor.resource-watch :as resource-watch]
            [editor.ui :as ui]
            [editor.ui.fuzzy-choices :as fuzzy-choices]
            [editor.util :as util]
            [editor.workspace :as workspace]
            [util.coll :as coll :refer [pair]]
            [util.defonce :as defonce]
            [util.eduction :as e]
            [util.fn :as fn]
            [util.path :as path])
  (:import [com.defold.control ExtendedTreeViewSkin LazyTreeItem]
           [editor.resource FileResource]
           [java.io File]
           [java.nio.file Path Paths]
           [javafx.beans.value ChangeListener]
           [javafx.collections FXCollections]
           [javafx.geometry Pos]
           [javafx.scene Node Parent]
           [javafx.scene.control Button ComboBox ContentDisplay Label SelectionMode TextField TitledPane ToggleButton Tooltip TreeCell TreeItem TreeView]
           [javafx.scene.input Clipboard ClipboardContent DragEvent KeyCode KeyEvent MouseEvent TransferMode]
           [javafx.scene.layout AnchorPane HBox Priority VBox]
           [javafx.scene.paint Color]
           [javafx.scene.shape SVGPath]
           [javafx.stage Stage]
           [javafx.util StringConverter]
           [org.apache.commons.io FilenameUtils]))

;; Implementation note: tree item values are either:
;; - AssetGroup instances: grouping folders that are not implied to be resources
;; - Resource instances: resources
;; This means the selection is not guaranteed to only contain resources.

(set! *warn-on-reflection* true)

(def ^:private empty-string-array (into-array String []))

(defn- ->path [s]
  (Paths/get s empty-string-array))

(defonce/record AssetGroup [message children])

(defn- asset-group? [x]
  (instance? AssetGroup x))

(defn- list-children [asset-group-or-resource]
  (e/filter
    #(or (asset-group? %)
         (and (resource/loaded? %)
              (not (resource/internal? %))))
    (if (asset-group? asset-group-or-resource)
      (:children asset-group-or-resource)
      (resource/children asset-group-or-resource))))

(defn tree-item
  ^TreeItem [asset-group-or-resource]
  (LazyTreeItem. asset-group-or-resource list-children))

(handler/register-menu! ::resource-menu
  [menu-items/open-selected
   menu-items/open-as
   menu-items/separator
   {:label (localization/message "command.edit.copy-resource-path")
    :command :edit.copy-resource-path}
   {:label (localization/message "command.edit.copy-absolute-path")
    :command :edit.copy-absolute-path}
   {:label (localization/message "command.edit.copy-require-path")
    :command :edit.copy-require-path}
   menu-items/separator
   {:label (localization/message "command.file.show-in-desktop")
    :icon "icons/32/Icons_S_14_linkarrow.png"
    :command :file.show-in-desktop}
   {:label (localization/message "command.file.show-references")
    :command :file.show-references}
   {:label (localization/message "command.file.show-dependencies")
    :command :file.show-dependencies}
   menu-items/separator
   menu-items/show-overrides
   menu-items/pull-up-overrides
   menu-items/push-down-overrides
   menu-items/separator
   {:label (localization/message "command.file.new")
    :command :file.new
    :expand true
    :icon "icons/64/Icons_29-AT-Unknown.png"}
   {:label (localization/message "command.file.new.any-file")
    :command :file.new
    :user-data {:any-file true}
    :icon "icons/64/Icons_29-AT-Unknown.png"}
   {:label (localization/message "command.file.new-folder")
    :command :file.new-folder
    :icon "icons/32/Icons_01-Folder-closed.png"}
   menu-items/separator
   {:label (localization/message "command.edit.cut")
    :command :edit.cut}
   {:label (localization/message "command.edit.copy")
    :command :edit.copy}
   {:label (localization/message "command.edit.paste")
    :command :edit.paste}
   {:label (localization/message "command.edit.delete")
    :command :edit.delete
    :icon "icons/32/Icons_M_06_trash.png"}
   menu-items/separator
   {:label (localization/message "command.edit.rename")
    :command :edit.rename}
   (menu-items/separator-with-id ::context-menu-end)])

(def fixed-resource-paths #{"/" "/game.project"})

(defn deletable-resource? [x]
  (and (resource/resource? x)
       (resource/editable? x)
       (not (resource/read-only? x))
       (not (fixed-resource-paths (resource/proj-path x)))))

(defn- roots [resources]
  {:pre [(coll/every? resource/resource? resources)]}
  (let [path->resource (coll/pair-map-by (comp ->path resource/proj-path) identity resources)
        roots (loop [paths (keys path->resource)
                     roots []]
                (if-let [^Path path (first paths)]
                  (let [roots (if (empty? (filter (fn [^Path p] (.startsWith path p)) roots))
                                (conj roots path)
                                roots)]
                    (recur (rest paths) roots))
                  roots))]
    (mapv path->resource roots)))

(defn- temp-resource-file! [^File dir resource]
  (let [resource-type (resource/resource-type resource)
        export-name-fn (:export-name-fn resource-type)
        ^String export-name (export-name-fn resource)
        target (File. dir export-name)]
    (if (= :file (resource/source-type resource))
      (with-open [in (io/input-stream resource)
                  out (io/output-stream target)]
        (io/copy in out))
      (do
        (fs/create-directories! target)
        (doseq [c (:children resource)]
          (temp-resource-file! target c))))
    target))

(defn- fileify-resources! [resources]
  (let [dnd-directory (fs/create-temp-directory! "asset-dnd")]
    (mapv (fn [r]
            (if (resource/file-resource? r)
              (io/file r)
              (temp-resource-file! dnd-directory r)))
          resources)))

(defn delete [resources]
  (when (not (empty? resources))
    (let [workspace (resource/workspace (first resources))]
      (doseq [resource resources]
        (let [f (File. (resource/abs-path resource))]
          (fs/move-to-trash! f {:fail :silently})))
      (workspace/resource-sync! workspace))))

(defn- copy [files]
  (let [cb (Clipboard/getSystemClipboard)
        content (ClipboardContent.)]
    (.putFiles content files)
    (.setContent cb content)))

(handler/defhandler :edit.copy :asset-browser
  (enabled? [selection]
    (coll/any? resource/resource? selection))
  (run [selection]
    (copy (fileify-resources! (roots (filterv resource/resource? selection))))))

(defn- select-resource!
  ([asset-browser resource]
   (select-resource! asset-browser resource nil))
  ([asset-browser resource {:keys [scroll?]
                            :or   {scroll? false}
                            :as opts}]
   ;; This is a hack!
   ;; The reason is that the FileResource 'next' fetched prior to the deletion
   ;; may have changed after the deletion, due to the 'children' field in the record.
   ;; This is why we can't use ui/select! directly, but do our own implementation based on path.
   (let [^TreeView raw-tree-view (g/node-value asset-browser :raw-tree-view)
         find-item (fn [^TreeView tv path]
                     (coll/first-where
                       (fn [^TreeItem tree-item]
                         (let [item (.getValue tree-item)]
                           (and (resource/resource? item)
                                (= path (resource/proj-path item)))))
                       (ui/tree-item-seq (.getRoot tv))))
         path (resource/resource->proj-path resource)
         ^TreeView tree-view (g/node-value asset-browser :tree-view)
         tree-item (or (find-item tree-view path)
                       (when (g/node-value asset-browser :filter-enabled)
                         (if-let [close-fn (ui/user-data raw-tree-view ::close-filter!)]
                           (close-fn)
                           (g/transact {:undoable false} (g/set-property asset-browser :filter-enabled false)))
                         (find-item (g/node-value asset-browser :tree-view) path)))]
     (when tree-item
       (let [^TreeView active-tv (g/node-value asset-browser :tree-view)]
         (doto (.getSelectionModel active-tv)
           (.clearSelection)
           (.select tree-item))
         (when scroll?
           (ui/scroll-tree-view-to-center-item! active-tv (.getRow active-tv tree-item))))))))

(defn delete? [selection]
  (and (disk-availability/available?)
       (coll/any? deletable-resource? selection)))

(handler/defhandler :edit.cut :asset-browser
  (enabled? [selection] (delete? selection))
  (run [selection selection-provider asset-browser]
    (let [next (g/with-auto-evaluation-context evaluation-context
                 (-> (handler/succeeding-selection selection-provider evaluation-context)
                     (handler/adapt-single resource/Resource evaluation-context)))
          cut-files-directory (fs/create-temp-directory! "asset-cut")
          resources (roots (filterv deletable-resource? selection))]
      (copy (mapv #(temp-resource-file! cut-files-directory %) resources))
      (delete resources)
      (when next
        (select-resource! asset-browser next)))))

(defn- unique
  [^File original exists-fn name-fn]
  (let [original-basename (FilenameUtils/getBaseName (.getAbsolutePath original))]
    (loop [^File f original]
      (if (exists-fn f)
        (let [path (.getAbsolutePath f)
              ext (FilenameUtils/getExtension path)
              new-path (str (FilenameUtils/getFullPath path)
                            (name-fn original-basename (FilenameUtils/getBaseName path))
                            (when (seq ext) (str "." ext)))]
          (recur (File. new-path)))
        f))))

(defn- taken-file-system-entry?
  [^File file]
  ;; This function is used to resolve conflicts when new files or folders are
  ;; introduced to the project. When a file is a symlink, the .exists method
  ;; will return false if the symlink target cannot be located. However, in this
  ;; case we also want to prevent the user from overwriting the symlink itself
  ;; if it refers to a non-existing path.
  (or (.exists file)
      (path/symlink? file)))

(defn- ensure-unique-dest-files
  [name-fn src-dest-pairs]
  (loop [[[src dest :as pair] & rest] src-dest-pairs
         new-names #{}
         ret []]
    (if pair
      (let [new-dest (unique dest #(or (taken-file-system-entry? %) (new-names %)) name-fn)]
        (recur rest (conj new-names new-dest) (conj ret [src new-dest])))
      ret)))

(defn- numbering-name-fn
  [original-basename basename]
  (let [suffix (string/replace basename original-basename "")]
    (if (.isEmpty suffix)
      (str original-basename "1")
      (str original-basename (inc (bigint suffix))))))

(defmulti resolve-conflicts (fn [strategy src-dest-pairs] strategy))

(defmethod resolve-conflicts :overwrite
  [_ src-dest-pairs]
  src-dest-pairs)

(defmethod resolve-conflicts :rename
  [_ src-dest-pairs]
  (ensure-unique-dest-files numbering-name-fn src-dest-pairs))

(defn- resolve-any-conflicts
  [localization src-dest-pairs]
  (let [files-by-existence (group-by (fn [[_src ^File dest]]
                                       (taken-file-system-entry? dest))
                                     src-dest-pairs)
        conflicts (get files-by-existence true)
        non-conflicts (get files-by-existence false [])]

    (if (coll/empty? conflicts)
      non-conflicts
      (when-let [strategy (dialogs/make-resolve-file-conflicts-dialog conflicts localization)]
        (into non-conflicts (resolve-conflicts strategy conflicts))))))

(defn- select-files! [workspace tree-view files]
  (let [selected-paths (mapv (partial resource/file->proj-path (workspace/project-directory workspace)) files)]
    (ui/user-data! tree-view ::pending-selection selected-paths)))

(defn- reserved-project-file [^File project-path ^File f]
  ;; The project-path is assumed to be canonical.
  (resource-watch/reserved-proj-path? project-path (resource/file->proj-path project-path f)))

(defn- illegal-copy-move-pairs [^File project-path prospect-pairs]
  ;; The project-path is assumed to be canonical.
  (seq (filter (comp (partial reserved-project-file project-path) second) prospect-pairs)))

(defn allow-resource-move?
  "Returns true if it is legal to move all the supplied source files
  to the specified target resource. Disallows moves that would place a
  parent below one of its own children, moves to a readonly
  destination, moves to the same path the file already resides in, and
  moves to reserved directories."
  [tgt-resource src-files]
  (and (disk-availability/available?)
       (resource/editable? tgt-resource)
       (not (resource/read-only? tgt-resource))
       (let [^Path tgt-path (-> tgt-resource resource/abs-path File. fs/to-folder .getAbsolutePath ->path)
             src-paths (map (fn [^File f] (-> f .getAbsolutePath ->path))
                            src-files)
             descendant (some (fn [^Path p] (or (.equals tgt-path (.getParent p))
                                                (.startsWith tgt-path p)))
                              src-paths)
             ;; Below is a bit of a hack to only perform the reserved paths check if the target
             ;; is the project root.
             possibly-reserved-tgt-files (when (= (resource/proj-path tgt-resource) "/")
                                           (map #(.toFile (.resolve tgt-path (.getName ^File %))) src-files))
             project-directory (workspace/project-directory (resource/workspace tgt-resource))]
         (and (nil? descendant)
              (nil? (some (partial reserved-project-file project-directory) possibly-reserved-tgt-files))))))

(defn paste? [files-on-clipboard? selection]
  (and files-on-clipboard?
       (disk-availability/available?)
       (= 1 (count selection))
       (let [selected-item (first selection)]
         (and (resource/resource? selected-item)
              (resource/editable? selected-item)
              (not (resource/read-only? selected-item))))))

(defn paste! [workspace target-resource src-files select-files! localization]
  (let [^File tgt-dir (reduce (fn [^File tgt ^File src]
                                (if (= tgt src)
                                  (.getParentFile ^File tgt)
                                  tgt))
                              (fs/to-folder (File. (resource/abs-path target-resource))) src-files)
        ;; We call File/.exists on each source file because they might have been
        ;; put on the clipboard and then deleted. We also rely on this to stop
        ;; ourselves from trying to read the target file from a broken symlink.
        ;; TODO: Maybe we should make a copy of the broken symlink instead?
        prospect-pairs (coll/into-> src-files []
                         (filter File/.exists)
                         (map (fn [^File src-file]
                                (let [tgt-file (File. tgt-dir (FilenameUtils/getName (.toString src-file)))]
                                  (pair src-file tgt-file)))))
        project-directory (workspace/project-directory workspace)]
    (when-not (coll/empty? prospect-pairs)
      (if-let [illegal (illegal-copy-move-pairs project-directory prospect-pairs)]
        (dialogs/make-info-dialog
          localization
          {:title (localization/message "dialog.asset-paste-reserved.title")
           :icon :icon/triangle-error
           :header (localization/message "dialog.asset-paste-reserved.header")
           :content (localization/message "dialog.asset-paste-reserved.content"
                                          {"directories" (string/join "\n" (map (comp (partial resource/file->proj-path project-directory) second) illegal))})})
        (let [pairs (ensure-unique-dest-files (fn [_ basename] (str basename "_copy")) prospect-pairs)]
          (doseq [[^File src-file ^File tgt-file] pairs]
            (fs/copy! src-file tgt-file {:target :merge}))
          (select-files! (mapv second pairs))
          (workspace/resource-sync! workspace))))))

(handler/defhandler :edit.paste :asset-browser
  (enabled? [selection] (paste? (.hasFiles (Clipboard/getSystemClipboard)) selection))
  (run [selection workspace asset-browser localization]
    (let [tree-view (g/node-value asset-browser :tree-view)
          resource (first selection)
          src-files (.getFiles (Clipboard/getSystemClipboard))
          dest-path (.toPath (io/file (resource/abs-path resource)))]
      (if-let [conflicting-file (coll/first-where
                                  (fn [^File src-file]
                                    (let [src-path (.toPath src-file)]
                                      (and (.startsWith dest-path src-path)
                                           (not= dest-path src-path))))
                                  src-files)]
        (let [res-proj-path (resource/proj-path resource)
              dest-proj-path (resource/file->proj-path (workspace/project-directory workspace) conflicting-file)]
          (notifications/show!
            (workspace/notifications workspace)
            {:type :error
             :id ::asset-circular-paste
             :message (localization/message
                        "notification.asset-browser.circular-paste.error"
                        {"source" dest-proj-path
                         "target" res-proj-path})}))
        (paste! workspace resource src-files (partial select-files! workspace tree-view) localization)))))

(defn- moved-files
  [^File src-file ^File dest-file files]
  (let [src-path (.toPath src-file)
        dest-path (.toPath dest-file)]
    (mapv (fn [^File f]
            ;; (.relativize "foo" "foo") == "" so a plain file rename foo.clj -> bar.clj call of
            ;; of (moved-files "foo.clj" "bar.clj" ["foo.clj"]) will (.resolve "bar.clj" "") == "bar.clj"
            ;; just as we want.
            (let [dest-file (.toFile (.resolve dest-path (.relativize src-path (.toPath f))))]
              [f dest-file]))
          files)))

(defn rename? [selection]
  (and (disk-availability/available?)
       (pos? (count selection))
       (coll/every?
         (fn [selected-item]
           (and (resource/resource? selected-item)
                (resource/editable? selected-item)
                (not (resource/read-only? selected-item))
                (not (fixed-resource-paths (resource/proj-path selected-item)))))
         selection)
       (case (into #{} (map resource/source-type) selection)
         #{:folder} (= 1 (count selection))
         #{:file} (and
                    (= 1 (count (into #{} (map resource/base-name) selection)))
                    (= (count selection) (count (into #{} (map resource/ext) selection))))
         false)))

(defn rename [resources new-base-name localization]
  {:pre [(string? new-base-name) (rename? resources)]}
  (let [workspace (resource/workspace (first resources))
        project-directory (workspace/project-directory workspace)
        dir (= :folder (resource/source-type (first resources)))
        rename-pairs (mapv
                       (fn [resource]
                         (let [resource-file (io/file resource)
                               parent (.getParent resource-file)
                               ext (resource/ext resource)]
                           (pair resource-file
                                 (io/file parent (cond-> new-base-name
                                                   (and (not dir) (coll/not-empty ext))
                                                   (str "." ext))))))
                       resources)]
    (when-not (some #(resource-watch/reserved-proj-path?
                       project-directory
                       (resource/file->proj-path project-directory (val %)))
                    rename-pairs)
      ;; plain case change causes irrelevant conflict on case-insensitive file systems
      ;; fs/move! handles this, no need to resolve
      (let [{case-changes true possible-conflicts false}
            (group-by #(path/same? (key %) (val %)) rename-pairs)]
        (when-let [resolved-conflicts (resolve-any-conflicts localization possible-conflicts)]
          (let [resolved-rename-pairs (into resolved-conflicts case-changes)]
            (when (seq resolved-rename-pairs)
              (workspace/resource-sync!
                workspace
                (into []
                      (mapcat (fn [[src-file dst-file]]
                                (let [src-files (vec (file-seq src-file))]
                                  (fs/move! src-file dst-file)
                                  (moved-files src-file dst-file src-files))))
                      resolved-rename-pairs)))))))))

(defn validate-new-resource-name [^File project-directory-file parent-path new-name]
  (let [prospect-path (str parent-path "/" new-name)]
    (when (resource-watch/reserved-proj-path? project-directory-file prospect-path)
      (localization/message "dialog.rename.error.reserved-name" {"name" new-name}))))

(handler/defhandler :edit.rename :asset-browser
  (enabled? [selection] (rename? selection))
  (run [selection workspace localization]
    (let [first-resource (first selection)
          dir (= :folder (resource/source-type first-resource))
          name (if dir
                 (resource/resource-name first-resource)
                 (resource/base-name first-resource))
          extensions (if dir [""] (mapv resource/ext selection))
          parent-paths (mapv (comp resource/parent-proj-path resource/proj-path) selection)
          project-directory (workspace/project-directory workspace)]
      (when-let [new-name (dialogs/make-rename-dialog
                            name
                            :localization localization
                            :title (if dir
                                     (localization/message "dialog.rename.header.folder")
                                     (localization/message "dialog.rename.header.files" {"n" (count selection)}))
                            :label (if dir
                                     (localization/message "dialog.rename.label.folder")
                                     (localization/message "dialog.rename.label.file"))
                            :extensions extensions
                            :validate (fn [file-name]
                                        (some #(validate-new-resource-name project-directory % file-name) parent-paths)))]
        (rename selection new-name localization)))))

(handler/defhandler :edit.delete :asset-browser
  (enabled? [selection] (delete? selection))
  (run [selection asset-browser selection-provider localization]
    (let [next (g/with-auto-evaluation-context evaluation-context
                 (-> (handler/succeeding-selection selection-provider evaluation-context)
                     (handler/adapt-single resource/Resource evaluation-context)))
          resources (roots (filterv deletable-resource? selection))]
      (when (if (= 1 (count resources))
              (dialogs/make-confirmation-dialog
                localization
                {:title (localization/message "dialog.asset-delete-single.title")
                 :icon :icon/circle-question
                 :header (localization/message "dialog.asset-delete-single.header"
                                               {"name" (resource/resource-name (first resources))})
                 :buttons [{:text (localization/message "dialog.button.cancel")
                            :cancel-button true
                            :default-button true
                            :result false}
                           {:text (localization/message "dialog.button.delete")
                            :variant :danger
                            :result true}]})
              (dialogs/make-info-dialog
                localization
                {:title (localization/message "dialog.asset-delete-multiple.title")
                 :icon :icon/circle-question
                 :header (localization/message "dialog.asset-delete-multiple.header")
                 :content {:text (localization/message
                                   "dialog.asset-delete-multiple.content"
                                   {"items" (->> resources
                                                 (e/map
                                                   #(localization
                                                      (localization/message "dialog.asset-delete-multiple.content.item"
                                                                            {"name" (resource/resource-name %)})))
                                                 (coll/join-to-string))})}
                 :buttons [{:text (localization/message "dialog.button.cancel")
                            :cancel-button true
                            :default-button true
                            :result false}
                           {:text (localization/message "dialog.button.delete")
                            :variant :danger
                            :result true}]}))
        (when (and (delete resources) next)
          (select-resource! asset-browser next))))))

(defn- create-template-file! [^String template ^File new-file]
  (let [base-name (FilenameUtils/getBaseName (str new-file))
        contents (workspace/replace-template-name template base-name)]
    (spit new-file contents)))

(handler/defhandler :file.new :global
  (label [user-data]
    (if-not user-data
      (localization/message "command.file.new")
      (let [rt (:resource-type user-data)]
        (or (:label rt) (:ext rt)))))
  (active? [selection selection-context evaluation-context]
    (or (= :global selection-context)
        (and (= :asset-browser selection-context)
             (= (count selection) 1)
             (some? (some-> (handler/adapt-single selection resource/Resource evaluation-context)
                            resource/abs-path)))))
  (enabled? [] (disk-availability/available?))
  (run [selection user-data asset-browser app-view prefs workspace project localization]
    (let [project-directory (workspace/project-directory workspace)
          base-folder (-> (or (some-> (g/with-auto-evaluation-context evaluation-context
                                        (handler/adapt-every selection resource/Resource evaluation-context))
                                      first
                                      resource/abs-path
                                      (File.))
                              project-directory)
                          fs/to-folder)
          rt (:resource-type user-data)
          any-file (:any-file user-data false)]
      (when-let [desired-file (dialogs/make-new-file-dialog
                                project-directory
                                base-folder
                                (when-not any-file
                                  (or (:label rt) (:ext rt)))
                                (:ext rt)
                                localization)]
        (when-let [[[_ ^File new-file]] (resolve-any-conflicts localization [[nil desired-file]])]
          (let [rt (if (and any-file (not rt))
                     (when-let [ext (second (re-find #"\.(.+)$" (.getName new-file)))]
                       (workspace/get-resource-type workspace ext))
                     rt)
                template (or (workspace/template workspace rt) "")]
            (create-template-file! template new-file))
          (workspace/resource-sync! workspace)
          (let [resource-map (g/raw-property-value (g/now) workspace :resource-map)
                new-resource-path (resource/file->proj-path project-directory new-file)
                resource (resource-map new-resource-path)]
            (when (resource/loaded? resource)
              (app-view/open-resource! app-view prefs localization project resource))
            (select-resource! asset-browser resource))))))
  (options [workspace user-data localization evaluation-context]
    (when (not user-data)
      (let [basis (:basis evaluation-context)

            base-columns
            (mapv #(mapv localization/message %)
                  [["resource.category.objects" "resource.category.scripts" "resource.category.shaders"]
                   ["resource.category.components"]
                   ["resource.category.resources" "resource.category.lights"]
                   ["resource.category.editor" "resource.category.project_settings" "resource.category.other"]])

            predefined-categories (into #{} cat base-columns)
            all-items (coll/into->
                        (resource/resource-types-by-type-ext basis workspace :editable)
                        []
                        (keep (fn [[_ext resource-type]]
                                (when (workspace/has-template? basis workspace resource-type)
                                  {:label (or (:label resource-type) (:ext resource-type))
                                   :icon (:icon resource-type)
                                   :category (or (:category resource-type)
                                                 (localization/message "resource.category.other"))
                                   :style (resource/type-style-classes resource-type)
                                   :command :file.new
                                   :user-data {:resource-type resource-type}}))))
            unlisted-categories (coll/into-> all-items []
                                  (map :category)
                                  (distinct)
                                  (remove predefined-categories))
            columns (cond-> base-columns
                      (not (coll/empty? unlisted-categories))
                      (conj unlisted-categories))]
        (with-meta
          (localization/natural-sort-by-label @localization all-items)
          {:layout :grid :columns columns})))))

(defn- resolve-sub-folder
  ^File [base-folder new-folder-name]
  (.toFile (path/resolve base-folder new-folder-name)))

(defn validate-new-folder-name [^File project-directory-file parent-path new-name]
  (let [prospect-path (str parent-path "/" new-name)]
    (when (resource-watch/reserved-proj-path? project-directory-file prospect-path)
      (format "The name %s is reserved" new-name))))

(defn new-folder? [selection]
  (and (disk-availability/available?)
       (= (count selection) 1)
       (let [selected-item (first selection)]
         (and (resource/resource? selected-item)
              (resource/editable? selected-item)
              (not (resource/read-only? selected-item))
              (some? (resource/abs-path selected-item))))))

(handler/defhandler :file.new-folder :asset-browser
  (enabled? [selection] (new-folder? selection))
  (run [selection workspace asset-browser localization]
    (let [parent-resource (first selection)
          parent-path (resource/proj-path parent-resource)
          parent-path (if (= parent-path "/") "" parent-path) ; special case because the project root dir ends in /
          base-folder (fs/to-folder (File. (resource/abs-path parent-resource)))
          project-directory (workspace/project-directory workspace)
          options {:validate (partial validate-new-folder-name project-directory parent-path)
                   :localization localization}]
      (when-let [new-folder-name (dialogs/make-new-folder-dialog options)]
        (let [desired-folder (resolve-sub-folder base-folder new-folder-name)]
          (when-let [[[_ new-folder]] (resolve-any-conflicts localization [[nil desired-folder]])]
            (fs/create-directories! new-folder)
            (workspace/resource-sync! workspace)
            (select-resource! asset-browser (workspace/file-resource workspace new-folder))))))))

(defn- selected-or-active-resource
  [selection active-resource user-data evaluation-context]
  (or (when (resource/resource? user-data) user-data)
      (handler/adapt-single selection resource/Resource evaluation-context)
      active-resource))

(handler/defhandler :file.show-in-assets :global
  (active? [active-resource selection user-data evaluation-context] (selected-or-active-resource selection active-resource user-data evaluation-context))
  (enabled? [active-resource selection user-data evaluation-context]
    (when-let [r (selected-or-active-resource selection active-resource user-data evaluation-context)]
      (resource/exists? r)))
  (run [active-resource asset-browser selection main-stage user-data]
    (when-let [r (g/with-auto-evaluation-context evaluation-context
                   (selected-or-active-resource selection active-resource user-data evaluation-context))]
      (app-view/show-asset-browser! (.getScene ^Stage main-stage))
      (select-resource! asset-browser r {:scroll? true}))))

(defn- asset-group-or-resource->id [asset-group-or-resource]
  {:post [(some? %)]}
  (if (asset-group? asset-group-or-resource)
    (:message asset-group-or-resource)
    (resource/proj-path asset-group-or-resource)))

(defn- tree-item->id [^TreeItem tree-item]
  (-> tree-item .getValue asset-group-or-resource->id))

(defn- sync-tree! [old-root new-root]
  (let [expanded (->> old-root
                      ui/tree-item-seq
                      (coll/pair-map-by tree-item->id TreeItem/.isExpanded))]
    (doseq [^TreeItem item (ui/tree-item-seq new-root)]
      (when (get expanded (tree-item->id item))
        (.setExpanded item true)))))

(def ^:private assets-message (localization/message "pane.assets"))
(def ^:private dependencies-message (localization/message "assets.dependencies"))
(def ^:private filtered-assets-message (localization/message "assets.filter.results"))

(def ^:private type-group-specs
  [{:id :group/spine
    :message (localization/message "assets.filter.group.spine")
    :exts #{"skeleton" "spine" "spinejson" "skel" "spinescene" "spinemodel" "dbbin" "dbproj"}
    :always-show? true}
   {:id :group/images
    :message (localization/message "assets.filter.group.images")
    :exts #{"png" "jpg" "jpeg" "webp" "gif" "bmp" "tga" "tif" "tiff" "psd" "psb"}}
   {:id :group/scripts
    :message (localization/message "assets.filter.group.scripts")
    :exts #{"script" "gui_script" "render_script" "editor_script" "lua"}}
   {:id :group/shaders
    :message (localization/message "assets.filter.group.shaders")
    :exts #{"vp" "fp" "cp" "material" "render"}}
   {:id :group/audio
    :message (localization/message "assets.filter.group.audio")
    :exts #{"wav" "ogg"}}])

(def ^:private type-group-exts
  (into {} (map (juxt :id :exts)) type-group-specs))

(defn collect-file-resources
  "Collect all visible loaded file resources under resource-tree.
  When include-dependencies? is false, top-level dependency/builtin subtrees are skipped."
  [resource-tree include-dependencies?]
  (when resource-tree
    (let [root-children (if include-dependencies?
                          (resource/children resource-tree)
                          (filterv resource/file-resource? (resource/children resource-tree)))
          out (transient [])]
      (letfn [(walk [res]
                (when (and (resource/loaded? res)
                           (not (resource/internal? res)))
                  (if (= :file (resource/source-type res))
                    (conj! out res)
                    (doseq [child (resource/children res)]
                      (walk child)))))]
        (doseq [child root-children]
          (walk child)))
      (persistent! out))))

(defn- resource-ext-lower [res]
  (let [ext (resource/ext res)]
    (if (string/blank? ext) "" (string/lower-case ext))))

(defn available-type-options
  "Build ordered type filter options from the collected file resources:
  All Types, All Assets (Flat), Spine & category groups, and concrete extensions."
  [resources localization-state]
  (let [total (count resources)
        by-ext (group-by resource-ext-lower resources)
        all-opt {:id :all
                 :label (str (localization-state (localization/message "assets.filter.all-types")) " (" total ")")
                 :count total}
        flat-opt {:id :all-flat
                  :label (str (localization-state (localization/message "assets.filter.all-flat")) " (" total ")")
                  :count total}
        group-opts (coll/into-> type-group-specs []
                     (keep (fn [{:keys [id message exts always-show?]}]
                             (let [n (reduce + 0 (map #(count (get by-ext %)) exts))]
                               (when (or always-show? (pos? n))
                                 {:id id
                                  :label (str (localization-state message) " (" n ")")
                                  :count n})))))
        ext-opts (->> by-ext
                      (keep (fn [[ext items]]
                              (when (and (not (string/blank? ext)) (seq items))
                                (let [rt (resource/resource-type (first items))
                                      raw-label (:label rt)
                                      localized-label (cond
                                                        (localization/message-pattern? raw-label) (localization-state raw-label)
                                                        (string? raw-label) raw-label
                                                        :else nil)
                                      base (if (and localized-label (not (string/blank? localized-label)))
                                             (str localized-label " (." ext ")")
                                             (str "." ext))]
                                  {:id [:ext ext]
                                   :ext ext
                                   :sort-key base
                                   :label (str base " [" (count items) "]")
                                   :count (count items)}))))
                      (sort (fn [a b] (.compare util/natural-order ^String (:sort-key a) ^String (:sort-key b))))
                      vec)]
    (into (into [all-opt flat-opt] group-opts) ext-opts)))

(defn- ext-matches-pattern? [^String ext ^String pattern]
  (if (string/includes? pattern "*")
    (let [regex (re-pattern (str "^" (string/replace (java.util.regex.Pattern/quote pattern) "*" "\\E.*\\Q") "$"))]
      (boolean (re-matches regex ext)))
    (= ext pattern)))

(defn parse-custom-type-input
  "Parse text typed into the editable asset type ComboBox.
  Matches known preset option labels first; otherwise splits custom suffixes
  (separated by comma/space/semicolon, optional leading '.' or '*.', supports '*' wildcards)
  into [:custom-exts [pattern ...]]. Blank input returns :all."
  [input options]
  (let [trimmed (string/trim (or input ""))]
    (if (string/blank? trimmed)
      :all
      (if-let [preset (coll/first-where
                        #(and (map? %)
                              (string? (:label %))
                              (= (string/lower-case trimmed) (string/lower-case (:label %))))
                        options)]
        (:id preset)
        (let [tokens (->> (string/split trimmed #"[\s,;|]+")
                          (map (fn [tok]
                                 (-> tok
                                     string/trim
                                     (string/replace #"^\*\." "")
                                     (string/replace #"^\.+" "")
                                     string/lower-case)))
                          (remove string/blank?)
                          distinct
                          vec)]
          (if (empty? tokens)
            :all
            [:custom-exts tokens]))))))

(defn filter-active?
  "Returns true when the asset browser should display a filtered flat list instead
  of the regular folder hierarchy."
  [filter-enabled filter-type filter-text]
  (and (boolean filter-enabled)
       (or (not= :all (or filter-type :all))
           (not (string/blank? filter-text)))))

(defn filter-resources
  "Filter file resources by type-id (:all, :all-flat, :group/*, [:ext ext], or
  [:custom-exts [pat ...]]) and optional query-text. Empty query-text lists all
  resources of the selected type in natural path order; non-empty query-text runs
  fuzzy path matching ranked by score.
  Returns {:resources [...] :matches {proj-path matching-indices}}."
  [resources type-id query-text]
  (let [type-id (or type-id :all)
        by-type (cond
                  (or (= :all type-id) (= :all-flat type-id))
                  (vec resources)

                  (contains? type-group-exts type-id)
                  (let [exts (get type-group-exts type-id)]
                    (filterv #(contains? exts (resource-ext-lower %)) resources))

                  (and (vector? type-id) (= :ext (first type-id)))
                  (let [target-ext (second type-id)]
                    (filterv #(= target-ext (resource-ext-lower %)) resources))

                  (and (vector? type-id) (= :custom-exts (first type-id)))
                  (let [patterns (second type-id)]
                    (filterv (fn [r]
                               (let [ext (resource-ext-lower r)]
                                 (and (not (string/blank? ext))
                                      (coll/any? #(ext-matches-pattern? ext %) patterns))))
                             resources))

                  :else
                  (vec resources))
        trimmed (string/trim (or query-text ""))]
    (if (string/blank? trimmed)
      {:resources (vec (sort (fn [a b]
                               (.compare util/natural-order
                                         ^String (resource/proj-path a)
                                         ^String (resource/proj-path b)))
                             by-type))
       :matches {}}
      (let [wrapped (mapv (fn [r] {:resource r :path (resource/proj-path r)}) by-type)
            matched (fuzzy-choices/filter-options :path :path trimmed wrapped)]
        {:resources (mapv :resource matched)
         :matches (into {} (map (fn [entry] [(:path entry) (fuzzy-choices/matching-indices entry)])) matched)}))))

(defn- with-dependencies-subtree [resource-tree]
  (let [children (:children resource-tree)
        [file-resources dep-resources] (coll/separate-by resource/file-resource? children)]
    (->AssetGroup
      assets-message
      (-> []
          (cond->
            (not (coll/empty? dep-resources))
            (conj (->AssetGroup dependencies-message dep-resources)))
          (conj (assoc resource-tree :children file-resources))))))

(defn- apply-default-expansion! [^TreeItem root]
  (run!
    (fn [^TreeItem child]
      (when (resource/resource? (.getValue child))
        (.setExpanded child true)))
    (.getChildren root)))

(g/defnk produce-tree-root
  [^TreeView raw-tree-view resource-tree filter-enabled filter-type filter-text filter-include-deps]
  (let [old-root (.getRoot raw-tree-view)
        was-filtered (boolean (:filtered? (ui/user-data raw-tree-view ::filter-display)))
        active? (filter-active? filter-enabled filter-type filter-text)]
    (if active?
      (let [_ (when (and old-root (not was-filtered))
                (ui/user-data! raw-tree-view ::saved-expanded
                               (->> old-root
                                    ui/tree-item-seq
                                    (coll/pair-map-by tree-item->id TreeItem/.isExpanded))))
            all-files (collect-file-resources resource-tree filter-include-deps)
            {:keys [resources matches]} (filter-resources all-files filter-type filter-text)
            new-root (tree-item (->AssetGroup filtered-assets-message resources))]
        (ui/user-data! raw-tree-view ::filter-display {:filtered? true :matches matches :count (count resources)})
        (when-let [update-fn (ui/user-data raw-tree-view ::on-filter-updated)]
          (update-fn (count resources) true))
        new-root)
      (let [new-root (tree-item (with-dependencies-subtree resource-tree))]
        (ui/user-data! raw-tree-view ::filter-display {:filtered? false :matches nil :count nil})
        (if (and was-filtered (ui/user-data raw-tree-view ::saved-expanded))
          (let [saved (ui/user-data raw-tree-view ::saved-expanded)]
            (doseq [^TreeItem item (ui/tree-item-seq new-root)]
              (when (get saved (tree-item->id item))
                (.setExpanded item true))))
          (do
            (sync-tree! old-root new-root)
            (when-not old-root (apply-default-expansion! new-root))))
        (when-let [update-fn (ui/user-data raw-tree-view ::on-filter-updated)]
          (update-fn nil false))
        new-root))))

(defn- auto-expand [items selected-ids]
  (not-every? false?
              (map (fn [^TreeItem item]
                     (let [id (tree-item->id item)
                           selected (boolean (selected-ids id))
                           expanded (auto-expand (.getChildren item) selected-ids)]
                       (when expanded (.setExpanded item expanded))
                       (or selected expanded)))
                   items)))

(defn- sync-selection!
  [^TreeView tree-view selected-ids old-tree-view-ids]
  (let [root (.getRoot tree-view)
        selection-model (.getSelectionModel tree-view)]
    (.clearSelection selection-model)
    (when (and root (seq selected-ids))
      (let [selected-ids (set selected-ids)]
        (auto-expand (.getChildren root) selected-ids)
        (let [count (.getExpandedItemCount tree-view)
              selected-indices (filterv #(selected-ids (tree-item->id (.getTreeItem tree-view %))) (range count))]
          (when (not (coll/empty? selected-indices))
            (ui/select-indices! tree-view selected-indices)
            (when-not (= old-tree-view-ids selected-ids)
              (ui/scroll-tree-view-to-encompass-selection! tree-view))))))))

(defn- update-tree-view-selection!
  [^TreeView tree-view selected-ids old-tree-view-ids]
  (sync-selection! tree-view selected-ids old-tree-view-ids)
  tree-view)

(defn- update-tree-view-root!
  [^TreeView tree-view ^TreeItem root selected-ids old-tree-view-ids]
  (when root
    (.setExpanded root true)
    (.setRoot tree-view root))
  (sync-selection! tree-view selected-ids old-tree-view-ids)
  tree-view)

(defn track-active-tab? [prefs]
  (prefs/get prefs [:asset-browser :track-active-tab]))

(g/defnk produce-tree-view
  [^TreeView raw-tree-view ^TreeItem root active-resource prefs]
  (let [old-tree-view-ids (into #{}
                                (comp
                                  (remove nil?)
                                  (map tree-item->id))
                                (.getSelectedItems (.getSelectionModel raw-tree-view)))
        selected-ids (or (ui/user-data raw-tree-view ::pending-selection)
                         (when (and (track-active-tab? prefs) active-resource)
                           [(asset-group-or-resource->id active-resource)])
                         (mapv asset-group-or-resource->id (ui/selection raw-tree-view)))]
    (ui/user-data! raw-tree-view ::pending-selection nil)
    (cond
      ;; different roots?
      (not (identical? (.getRoot raw-tree-view) root))
      (update-tree-view-root! raw-tree-view root selected-ids old-tree-view-ids)

      ;; same root, different selection?
      (not (= (set selected-ids) (into #{} (map asset-group-or-resource->id) (ui/selection raw-tree-view))))
      (update-tree-view-selection! raw-tree-view selected-ids old-tree-view-ids)

      :else
      raw-tree-view)))

(defn- drag-detected [^MouseEvent e selection]
  (let [resources (roots (filterv resource/resource? selection))
        files (fileify-resources! resources)
        paths (->> resources
                   (mapv resource/proj-path)
                   (string/join "\n"))
        db (.startDragAndDrop ^Node (.getSource e) TransferMode/COPY_OR_MOVE)
        content (ClipboardContent.)]
    (when (= 1 (count resources))
      (.setDragView db (icons/get-image (workspace/resource-icon (first resources)) 16)
                    0 16))
    (.putFiles content files)
    (.putString content paths)
    (.setContent db content)
    (.consume e)))

(defn- target [^Node node]
  (when node
    (if (instance? TreeCell node)
      node
      (target (.getParent node)))))

(defn- drag-entered [^DragEvent e]
  (let [^TreeCell cell (target (.getTarget e))]
    (when (and cell (not (.isEmpty cell)))
      (let [item (.getValue (.getTreeItem cell))]
        (when (and (resource/resource? item)
                   (= :folder (resource/source-type item))
                   (resource/editable? item)
                   (not (resource/read-only? item)))
          (ui/add-style! cell "drop-target"))))))

(defn- drag-exited [^DragEvent e]
  (when-let [cell (target (.getTarget e))]
    (ui/remove-style! cell "drop-target")))

(defn- drag-over [^DragEvent e]
  (let [db (.getDragboard e)]
    (when-let [^TreeCell cell (target (.getTarget e))]
      (when (and (not (.isEmpty cell))
                 (.hasFiles db))
        (let [tgt-resource (-> cell (.getTreeItem) (.getValue))]
          (when (allow-resource-move? tgt-resource (.getFiles db))
            ;; Allow move only if the drag source was also the tree view.
            (if (= (.getTreeView cell) (.getGestureSource e))
              (.acceptTransferModes e TransferMode/COPY_OR_MOVE)
              (.acceptTransferModes e (into-array TransferMode [TransferMode/COPY])))
            (.consume e)))))))

(defn- drag-move-files [dragged-pairs]
  (into [] (mapcat (fn [[src tgt]]
                     (let [src-files (doall (file-seq src))]
                       (fs/move! src tgt)
                       (moved-files src tgt src-files)))
                   dragged-pairs)))

(defn- drag-copy-files [dragged-pairs]
  (doseq [[^File src ^File tgt] dragged-pairs]
    (fs/copy! src tgt {:fail :silently}))
  [])

(defn- fixed-move-source [^File project-path [^File src ^File _tgt]]
  (contains? fixed-resource-paths (resource/file->proj-path project-path src)))

(defn drop-files! [workspace dragged-pairs move?]
  (let [project-directory (workspace/project-directory workspace)]
    (when (seq dragged-pairs)
      (let [moved (if move?
                    (let [{move-pairs false copy-pairs true} (group-by (partial fixed-move-source project-directory) dragged-pairs)]
                      (drag-copy-files copy-pairs)
                      (drag-move-files move-pairs))
                    (drag-copy-files dragged-pairs))]
        moved))))

(defn- drag-dropped [^DragEvent e localization]
  (let [db (.getDragboard e)]
    (when (.hasFiles db)
      (let [target (-> e (.getTarget) ^TreeCell (target))
            tree-view (.getTreeView target)
            resource (-> target (.getTreeItem) (.getValue))
            ^Path tgt-dir-path (.toPath (fs/to-folder (File. (resource/abs-path resource))))
            workspace (resource/workspace resource)
            move? (and (= (.getGestureSource e) tree-view)
                       (coll/every? (fn [^File f]
                                      (let [res (workspace/file-resource workspace f)]
                                        (and (resource/editable? res)
                                             (not (resource/read-only? res)))))
                                    (.getFiles db)))
            pairs (->> (.getFiles db)
                       (mapv (fn [^File f] [f (.toFile (.resolve tgt-dir-path (.getName f)))]))
                       (resolve-any-conflicts localization)
                       (vec))]
        (when (seq pairs)
          (let [moved (drop-files! workspace pairs move?)]
            (select-files! workspace tree-view (mapv second pairs))
            (workspace/resource-sync! workspace moved))))))
  (.setDropCompleted e true)
  (.consume e))

(defonce/record SelectionProvider [asset-browser]
  handler/SelectionProvider
  (selection [_this evaluation-context]
    (ui/selection (g/node-value asset-browser :tree-view evaluation-context)))
  (succeeding-selection [_this evaluation-context]
    (let [tree-view (g/node-value asset-browser :tree-view evaluation-context)]
      (->> (ui/selection-root-items tree-view asset-group-or-resource->id)
           (ui/succeeding-selection tree-view))))
  (alt-selection [_this _evaluation-context] []))

(defn- describe-tree-cell [localization-state on-drag-dropped ^TreeView tree-view item]
  (cond
    (nil? item)
    {}

    (asset-group? item)
    {:text (localization-state (:message item))
     :graphic {:fx/type ui/image-icon :path "icons/32/Icons_03-Builtins.png" :size 16.0}}

    :else
    (let [filter-display (ui/user-data tree-view ::filter-display)
          filtered? (boolean (:filtered? filter-display))]
      (if filtered?
        (let [proj-path (resource/proj-path item)
              matching-indices (get (:matches filter-display) proj-path)]
          {:text nil
           :style-class (into ["cell" "indexed-cell" "tree-cell"] (resource/style-classes item))
           :on-drag-over drag-over
           :on-drag-entered drag-entered
           :on-drag-exited drag-exited
           :on-drag-dropped on-drag-dropped
           :graphic {:fx/type fx.h-box/lifecycle
                     :alignment :center-left
                     :spacing 5.0
                     :children [{:fx/type ui/image-icon :path (workspace/resource-icon item) :size 16.0}
                                (fuzzy-choices/make-matched-text-flow-cljfx proj-path matching-indices)]}})
        {:text (resource/resource-name item)
         :style-class (into ["cell" "indexed-cell" "tree-cell"] (resource/style-classes item))
         :on-drag-over drag-over
         :on-drag-entered drag-entered
         :on-drag-exited drag-exited
         :on-drag-dropped on-drag-dropped
         :graphic {:fx/type ui/image-icon :path (workspace/resource-icon item) :size 16.0}}))))

(def ^:private ext-with-tree-view-props
  (fx/make-ext-with-props fx.tree-view/props))

(ui/defc asset-tree-view
  {:compose [{:fx/type fx/ext-watcher :ref (:localization props) :key :localization-state}]}
  [{:keys [tree-view localization-state on-drag-dropped]}]
  {:fx/type ext-with-tree-view-props
   :desc {:fx/type ui/ext-value :value tree-view}
   :props {:cell-factory {:fx/cell-type fx.tree-cell/lifecycle
                          :describe (fn/partial #'describe-tree-cell localization-state on-drag-dropped tree-view)}}})

(defn- make-filter-icon ^SVGPath []
  (doto (SVGPath.)
    (.setContent "M1.5 2 L12.5 2 L8.2 7.2 L8.2 12 L5.8 10.7 L5.8 7.2 Z")
    (.setFill Color/TRANSPARENT)
    (.setStroke (Color/web "#c8ccd4"))
    (.setStrokeWidth 1.25)
    (.setMouseTransparent true)))

(defn- find-ancestor-titled-pane ^TitledPane [^Node node]
  (loop [^Parent p (.getParent node)]
    (when p
      (if (instance? TitledPane p)
        ^TitledPane p
        (recur (.getParent p))))))

(defn- install-filter-ui! [asset-browser workspace ^TreeView tree-view localization]
  (let [parent (.getParent tree-view)
        titled-pane (find-ancestor-titled-pane tree-view)
        header-host (when titled-pane (.getParent titled-pane))]
    (when (instance? AnchorPane parent)
      (let [updating-types (atom false)
            ^ComboBox type-combo (doto (ComboBox.)
                                   (.setId "assets-filter-type")
                                   (.setEditable true)
                                   (.setMaxWidth Double/MAX_VALUE))
            ^TextField type-editor (.getEditor type-combo)
            ^ToggleButton deps-btn (doto (ToggleButton. (localization (localization/message "assets.filter.include-deps")))
                                     (.setId "assets-filter-deps")
                                     (.setFocusTraversable false)
                                     (.setTooltip (Tooltip. (localization (localization/message "assets.filter.include-deps-tooltip")))))
            ^TextField search-field (doto (TextField.)
                                      (.setId "assets-filter-text")
                                      (.setPromptText (localization (localization/message "assets.filter.search-prompt"))))
            ^Label count-label (doto (Label. "")
                                 (.setId "assets-filter-count"))
            ^Button clear-btn (doto (Button. "×")
                                (.setId "assets-filter-clear")
                                (.setFocusTraversable false)
                                (.setTooltip (Tooltip. (localization (localization/message "assets.filter.clear-tooltip")))))
            row1 (doto (HBox. 4.0 (into-array Node [type-combo deps-btn]))
                   (.setAlignment Pos/CENTER_LEFT))
            row2 (doto (HBox. 4.0 (into-array Node [search-field count-label clear-btn]))
                   (.setAlignment Pos/CENTER_LEFT))
            ^VBox filter-bar (doto (VBox. 4.0 (into-array Node [row1 row2]))
                               (.setId "assets-filter-bar")
                               (.setVisible false)
                               (.setManaged false))
            ^ToggleButton toggle-btn (doto (ToggleButton.)
                                       (.setId "assets-filter-toggle")
                                       (.setFocusTraversable false)
                                       (.setContentDisplay ContentDisplay/GRAPHIC_ONLY)
                                       (.setGraphic (make-filter-icon))
                                       (.setTooltip (Tooltip. (localization (localization/message "assets.filter.toggle-tooltip")))))
            refresh-types! (fn []
                             (let [resource-tree (g/node-value workspace :resource-tree)
                                   include-deps (boolean (g/node-value asset-browser :filter-include-deps))
                                   cur-type (or (g/node-value asset-browser :filter-type) :all)
                                   custom? (and (vector? cur-type) (= :custom-exts (first cur-type)))
                                   saved-text (when custom? (.getText type-editor))
                                   opts (available-type-options (collect-file-resources resource-tree include-deps) @localization)
                                   selected (when-not custom?
                                              (or (coll/first-where #(= cur-type (:id %)) opts) (first opts)))]
                               (reset! updating-types true)
                               (try
                                 (.setAll (.getItems type-combo) ^java.util.Collection opts)
                                 (if custom?
                                   (.setText type-editor (or saved-text ""))
                                   (do
                                     (.setValue type-combo selected)
                                     (.setText type-editor (if (= :all (:id selected)) "" (str (:label selected))))))
                                 (finally
                                   (reset! updating-types false)))))
            set-prop! (fn [prop val]
                        (g/transact {:undoable false} (g/set-property asset-browser prop val)))
            apply-filter! (fn []
                            (g/node-value asset-browser :tree-view)
                            (.refresh tree-view))
            set-filter-open! (fn [open?]
                               (let [open? (boolean open?)]
                                 (.setSelected toggle-btn open?)
                                 (.setVisible filter-bar open?)
                                 (.setManaged filter-bar open?)
                                 (set-prop! :filter-enabled open?)
                                 (when open?
                                   (refresh-types!))
                                 (apply-filter!)
                                 (if open?
                                   (ui/run-later
                                     (.requestFocus search-field)
                                     (.selectAll search-field))
                                   (.requestFocus tree-view))))]
        (HBox/setHgrow type-combo Priority/ALWAYS)
        (HBox/setHgrow search-field Priority/ALWAYS)
        (.setPromptText type-editor (localization (localization/message "assets.filter.type-prompt")))
        (.setConverter type-combo
                       (proxy [StringConverter] []
                         (toString [opt]
                           (cond
                             (map? opt) (if (= :all (:id opt)) "" (str (:label opt)))
                             (string? opt) opt
                             :else ""))
                         (fromString [text]
                           (let [opts (vec (.getItems type-combo))
                                 parsed (parse-custom-type-input text opts)]
                             (or (coll/first-where #(= parsed (:id %)) opts)
                                 {:id parsed :label (string/trim (or text ""))})))))
        (.setOnShowing type-combo (ui/event-handler _ (refresh-types!)))
        (.setOnAction type-combo
                      (ui/event-handler _
                        (when-not @updating-types
                          (let [val (.getValue type-combo)
                                opts (vec (.getItems type-combo))
                                type-id (cond
                                          (map? val) (:id val)
                                          (string? val) (parse-custom-type-input val opts)
                                          :else (parse-custom-type-input (.getText type-editor) opts))]
                            (set-prop! :filter-type type-id)
                            (apply-filter!)))))
        (.addListener (.textProperty type-editor)
                      (reify ChangeListener
                        (changed [_ _ _ new-text]
                          (when-not @updating-types
                            (let [opts (vec (.getItems type-combo))
                                  type-id (parse-custom-type-input new-text opts)]
                              (set-prop! :filter-type type-id)
                              (apply-filter!))))))
        (.setOnKeyPressed type-editor
                          (ui/event-handler event
                            (let [^KeyEvent ev event
                                  code (.getCode ev)]
                              (cond
                                (= KeyCode/ESCAPE code)
                                (do
                                  (if (not (string/blank? (.getText type-editor)))
                                    (do (.setText type-editor "")
                                        (set-prop! :filter-type :all)
                                        (apply-filter!))
                                    (set-filter-open! false))
                                  (.consume ev))

                                (= KeyCode/ENTER code)
                                (do
                                  (let [opts (vec (.getItems type-combo))
                                        type-id (parse-custom-type-input (.getText type-editor) opts)]
                                    (set-prop! :filter-type type-id)
                                    (apply-filter!))
                                  (.consume ev))

                                :else nil))))
        (.setOnAction deps-btn
                      (ui/event-handler _
                        (set-prop! :filter-include-deps (.isSelected deps-btn))
                        (refresh-types!)
                        (apply-filter!)))
        (.addListener (.textProperty search-field)
                      (reify ChangeListener
                        (changed [_ _ _ new-val]
                          (set-prop! :filter-text (or new-val ""))
                          (apply-filter!))))
        (.setOnKeyPressed search-field
                          (ui/event-handler event
                            (let [^KeyEvent ev event
                                  code (.getCode ev)]
                              (cond
                                (= KeyCode/ESCAPE code)
                                (do
                                  (if (not (string/blank? (.getText search-field)))
                                    (.setText search-field "")
                                    (set-filter-open! false))
                                  (.consume ev))

                                (= KeyCode/DOWN code)
                                (do
                                  (.requestFocus tree-view)
                                  (when (pos? (.getExpandedItemCount tree-view))
                                    (.select (.getSelectionModel tree-view) 0))
                                  (.consume ev))

                                (= KeyCode/ENTER code)
                                (do
                                  (when (pos? (.getExpandedItemCount tree-view))
                                    (when (empty? (.getSelectedItems (.getSelectionModel tree-view)))
                                      (.select (.getSelectionModel tree-view) 0))
                                    (.requestFocus tree-view)
                                    (ui/execute-command (ui/contexts (.getScene tree-view) true) :file.open-selected nil))
                                  (.consume ev))

                                :else nil))))
        (.setOnAction clear-btn
                      (ui/event-handler _
                        (let [has-text (not (string/blank? (.getText search-field)))
                              has-type (not= :all (g/node-value asset-browser :filter-type))]
                          (if (or has-text has-type)
                            (do
                              (.setText search-field "")
                              (set-prop! :filter-type :all)
                              (refresh-types!)
                              (apply-filter!)
                              (.requestFocus search-field))
                            (set-filter-open! false)))))
        (.setOnAction toggle-btn
                      (ui/event-handler _
                        (set-filter-open! (.isSelected toggle-btn))))
        (ui/user-data! tree-view ::on-filter-updated
                       (fn [cnt active?]
                         (.setText count-label (if active? (str cnt) ""))))
        (ui/user-data! tree-view ::close-filter! #(set-filter-open! false))
        (ui/user-data! tree-view ::open-filter! #(set-filter-open! true))
        ;; Wrap tree-view inside a VBox [filter-bar tree-view] anchored 0,0,0,0 in the AnchorPane.
        (let [^AnchorPane content-pane parent
              ^VBox wrapper (doto (VBox. 0.0)
                              (.setId "assets-container")
                              (.setMinHeight 0.0)
                              (.setMinWidth 0.0))
              mount-toggle! (fn []
                              (when (nil? (.getParent toggle-btn))
                                (let [tp (or (find-ancestor-titled-pane content-pane)
                                             (when-let [sc (.getScene content-pane)]
                                               (let [n (.lookup sc "#assets-pane")]
                                                 (when (instance? TitledPane n) ^TitledPane n))))
                                      host (when tp (.getParent tp))]
                                  (when (instance? AnchorPane host)
                                    (AnchorPane/setTopAnchor toggle-btn 3.0)
                                    (AnchorPane/setRightAnchor toggle-btn 30.0)
                                    (.add (.getChildren ^AnchorPane host) toggle-btn)))))]
          (.remove (.getChildren content-pane) tree-view)
          (VBox/setVgrow tree-view Priority/ALWAYS)
          (.addAll (.getChildren wrapper) ^"[Ljavafx.scene.Node;" (into-array Node [filter-bar tree-view]))
          (AnchorPane/setTopAnchor wrapper 0.0)
          (AnchorPane/setBottomAnchor wrapper 0.0)
          (AnchorPane/setLeftAnchor wrapper 0.0)
          (AnchorPane/setRightAnchor wrapper 0.0)
          (.add (.getChildren content-pane) wrapper)
          ;; Ctrl+F inside Assets pane opens/focuses the filter bar; Esc closes it.
          (.addEventFilter wrapper KeyEvent/KEY_PRESSED
            (ui/event-handler event
              (let [^KeyEvent ev event
                    code (.getCode ev)]
                (cond
                  (and (= KeyCode/F code) (.isShortcutDown ev) (not (.isShiftDown ev)) (not (.isAltDown ev)))
                  (do (set-filter-open! true) (.consume ev))

                  (and (= KeyCode/ESCAPE code) (.isVisible filter-bar))
                  (do (set-filter-open! false) (.consume ev))

                  :else nil))))
          (mount-toggle!)
          (when (nil? (.getParent toggle-btn))
            (.addListener (.parentProperty content-pane)
                          (reify ChangeListener
                            (changed [_ _ _ _] (mount-toggle!)))))
          (ui/user-data! tree-view ::filter-controls
                         {:toggle-btn toggle-btn :filter-bar filter-bar :type-combo type-combo
                          :search-field search-field :deps-btn deps-btn :clear-btn clear-btn :count-label count-label}))
        (refresh-types!)))))

(defn- setup-asset-browser [asset-browser workspace ^TreeView tree-view localization]
  (.setSelectionMode (.getSelectionModel tree-view) SelectionMode/MULTIPLE)
  (let [selection-provider (SelectionProvider. asset-browser)
        detected-handler (ui/event-handler e (drag-detected e (g/with-auto-evaluation-context evaluation-context (handler/selection selection-provider evaluation-context))))
        original-dispatcher (.getEventDispatcher tree-view)]
    (fx/create-component
      {:fx/type asset-tree-view
       :tree-view tree-view
       :localization localization
       :on-drag-dropped #(error-reporting/catch-all! (drag-dropped % localization))})
    (doto tree-view
      (.setShowRoot false)
      (.setSkin (ExtendedTreeViewSkin. tree-view))
      (ui/customize-tree-view! {:double-click-expand true})
      (ui/bind-double-click! :file.open-selected)
      (ui/bind-key-commands! {"Enter" :file.open-selected})
      (.addEventFilter DragEvent/DRAG_OVER (ui/event-handler e (ui/handle-tree-view-scroll-on-drag! tree-view e)))
      (.setEventDispatcher
        (ui/event-dispatcher event tail
          ;; by default, TreeView handles F2 as an edit operation. We override
          ;; the dispatcher here to bubble up the F2 key presses so they are
          ;; still handled upstream (e.g. if we use F2 shortcut for rename,
          ;; which is a default)
          (if (instance? KeyEvent event)
            (let [^KeyEvent event event]
              (if (and (= KeyCode/F2 (.getCode event))
                       (or (= KeyEvent/KEY_PRESSED (.getEventType event))
                           (= KeyEvent/KEY_RELEASED (.getEventType event))))
                event
                (.dispatchEvent original-dispatcher event tail)))
            (.dispatchEvent original-dispatcher event tail))))
      (.setOnDragDetected detected-handler)
      (ui/register-context-menu ::resource-menu)
      (ui/context! :asset-browser {:workspace workspace :asset-browser asset-browser :localization localization} selection-provider))
    (install-filter-ui! asset-browser workspace tree-view localization)))

(g/defnode AssetBrowser
  (property raw-tree-view TreeView)
  (property prefs g/Any)
  (property filter-enabled g/Bool (default false))
  (property filter-type g/Any (default :all))
  (property filter-text g/Str (default ""))
  (property filter-include-deps g/Bool (default false))

  (input resource-tree FileResource)
  (input active-resource resource/Resource :substitute nil)

  (output root TreeItem :cached produce-tree-root)
  (output tree-view TreeView :cached produce-tree-view))

(defn make-asset-browser [workspace tree-view prefs localization]
  (let [asset-browser (first
                        (g/tx-nodes-added
                          (g/transact
                            {:undoable false}
                            (g/make-nodes [asset-browser [AssetBrowser :raw-tree-view tree-view :prefs prefs]]
                              (g/connect workspace :resource-tree asset-browser :resource-tree)))))]
    (setup-asset-browser asset-browser workspace tree-view localization)
    asset-browser))
