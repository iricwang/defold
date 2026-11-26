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

(ns editor.skeletal-animation-io
  "Local import/export of authoring documents and their PNG assets. Authoring
  resources are separate from the Spine extension's compiled game resources."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as string]
            [editor.fs :as fs]
            [editor.skeletal-animation-atlas :as atlas]
            [editor.skeletal-animation-data :as data]
            [editor.skeletal-animation-native :as native]
            [editor.skeletal-animation-runtime-export :as runtime-export]
            [editor.skeletal-animation-sequence :as sequence]
            [editor.skeletal-animation-skel :as skel]
            [editor.skeletal-animation-spine :as spine]
            [editor.skeletal-animation-textures :as textures]
            [editor.skeletal-animation-upgrade :as upgrade]
            [util.coll :as coll])
  (:import [java.io File]
           [java.nio.file CopyOption Files OpenOption]
           [java.util Base64]
           [javax.imageio ImageIO]))

(set! *warn-on-reflection* true)

(defn read-image-alpha
  "Read a project PNG for mesh tracing on a worker thread."
  [project-root path]
  (let [root (.getCanonicalFile (io/file project-root))
        file (.getCanonicalFile (io/file root (string/replace path #"^/" "")))]
    (when-not (.startsWith (.toPath file) (.toPath root))
      (throw (ex-info "Mesh image must be inside the project." {:path path})))
    (let [image (ImageIO/read file)]
      (when-not image
        (throw (ex-info "Unable to read the mesh image." {:path path})))
      (let [width (.getWidth image)
            height (.getHeight image)
            pixels (.getRGB image 0 0 width height nil 0 width)
            alpha (byte-array (* width height))]
        (dotimes [index (alength pixels)]
          (aset-byte alpha index (unchecked-byte (unsigned-bit-shift-right (aget pixels index) 24))))
        {:width width :height height :alpha alpha}))))

(defn- safe-relative-path [path]
  (when-not (and (string? path)
                 (not (string/blank? path))
                 (not (string/starts-with? path "/"))
                 (not (string/includes? path "\\"))
                 (not (string/includes? path ":"))
                 (coll/not-any? #{"" "." ".."} (string/split path #"/" -1)))
    (throw (ex-info "Asset paths must be relative and cannot contain traversal components." {:path path})))
  path)

(defn- project-file
  ^File [^File root relative-path]
  (let [file (.getCanonicalFile (io/file root (safe-relative-path relative-path)))]
    (when-not (.startsWith (.toPath file) (.toPath root))
      (throw (ex-info "The path resolves outside the project." {:path relative-path})))
    file))

(defn- project-path [^File root ^File file]
  (str "/" (string/replace (str (.relativize (.toPath root) (.toPath file))) "\\" "/")))

(defn- image-references [source]
  (coll/into-> (range (count (get source "skins" []))) []
    (mapcat (fn [skin-index]
              (coll/into-> (get-in source ["skins" skin-index "attachments"] {}) []
                (mapcat (fn [[slot entries]]
                          (coll/into-> entries []
                            (mapcat (fn [[name attachment]]
                                      (when (contains? #{"region" "mesh" "linkedmesh"} (get attachment "type" "region"))
                                        (let [base (safe-relative-path (get attachment "path" (get attachment "name" name)))
                                              paths (if-let [value (sequence/decode (get attachment "sequence"))]
                                                      (sequence/frame-paths base value) [base])]
                                          (mapv (fn [path]
                                                  {:key-path ["skins" skin-index "attachments" slot name "path"]
                                                   :base-path base :path path
                                                   :png-path (if (string/ends-with? (string/lower-case path) ".png") path (str path ".png"))})
                                                paths)))))))))))))

(defn- validate-png! [^File file]
  (when-not (and (.isFile file)
                 (with-open [stream (io/input-stream file)]
                   (let [signature (byte-array 8)]
                     (and (= 8 (.read stream signature))
                          (= [-119 80 78 71 13 10 26 10] (vec signature)))))
                 (ImageIO/read file))
    (throw (ex-info "A referenced PNG image is missing or invalid." {:file (str file)})))
  file)

(defn- import-image-file [^File source-root ^File project-root images-path png-path]
  (let [images (io/file images-path)
        roots (into (if (string/blank? images-path) [] [(if (.isAbsolute images) images (io/file source-root images-path))])
                    [source-root (io/file source-root "images") project-root])
        candidates (mapv #(project-file (.getCanonicalFile ^File %) png-path) roots)]
    (if-let [file (coll/first-where #(.isFile ^File %) candidates)]
      (validate-png! file)
      (throw (ex-info "Could not find an image next to the Spine JSON or in its images folder."
                      {:path png-path :searched (mapv str candidates)})))))

(defn- available-asset-directory
  ^File [^File root stem kind]
  (loop [index 1]
    (let [directory (project-file root (str stem "_" kind (when (> index 1) (str "_" index))))]
      (if (.exists directory)
        (recur (inc index))
        directory))))

(defn- audio-references [source]
  (into
    (coll/into-> (get source "events") []
      (keep (fn [[name event]]
              (when-not (string/blank? (get event "audio"))
                {:key-path ["events" name "audio"] :path (safe-relative-path (get event "audio"))}))))
    (coll/into-> (get source "animations") []
      (mapcat (fn [[animation value]]
                (coll/into-> (vec (get value "events")) []
                  (keep-indexed (fn [index event]
                                  (when-not (string/blank? (get event "audio"))
                                    {:key-path ["animations" animation "events" index "audio"]
                                     :path (safe-relative-path (get event "audio"))})))))))))

(defn- audio-import-plan [^File source-root ^File project-root stem source]
  (let [references (audio-references source)
        audio-path (get-in source ["skeleton" "audio"] "")
        audio-root (io/file audio-path)
        audio-root (.getCanonicalFile (if (.isAbsolute audio-root) audio-root (io/file source-root audio-path)))
        directory (available-asset-directory project-root stem "audio")
        files (coll/into-> references {}
                (map (fn [{:keys [path]}]
                       [path {:source (project-file audio-root path)
                              :target (project-file directory path)}])))
        missing (filterv (fn [[_ {:keys [source]}]] (not (.isFile ^File source))) files)]
    {:directory directory
     :project-relative (pos? (count references))
     :files (coll/into-> files {} (remove (fn [[_ {:keys [source]}]] (not (.isFile ^File source)))))
     :warnings (mapv (fn [[path _]] (str "Missing event audio: " path " (searched " audio-root ").")) missing)
     ;; A project-relative identity is shared by preview and the exported game.
     :source (if (coll/empty? references) source
                 (reduce (fn [source {:keys [key-path path]}]
                           (assoc-in source key-path (subs (project-path project-root (project-file directory path)) 1)))
                         (assoc-in source ["skeleton" "audio"] "") references))}))

(defn- project-audio-warnings [^File root source]
  ;; Spine commonly writes ./audio even when no event uses audio. Only resolve
  ;; a directory when it has dependencies, and accept its leading current-dir
  ;; components without weakening attachment or parent-traversal validation.
  (if-let [references (coll/not-empty (audio-references source))]
    (let [directory (string/replace (get-in source ["skeleton" "audio"] "") #"^(?:\./)+" "")
          audio-root (if (contains? #{"" "."} directory) root (project-file root directory))]
      (coll/into-> references []
        (keep (fn [{:keys [path]}]
                (let [file (project-file audio-root path)]
                  (when-not (.isFile file) (str "Missing event audio: " path ".")))))
        (distinct)))
    []))

(defn- discover-spine-atlas
  ^File [^File source-file]
  (let [parent (.getParentFile source-file)
        name (.getName source-file)
        stem (string/replace name #"\.[^.]+$" "")
        candidates [(io/file parent (str stem ".atlas"))
                    (io/file parent (str stem ".atlas.txt"))
                    (io/file parent "textures.atlas")]]
    (coll/first-where #(.isFile ^File %) candidates)))

(defn- resolve-import-images
  "Resolve loose PNGs for every referenced attachment path. If any loose PNG is
  missing and a companion Spine .atlas exists next to file, slice the .atlas
  into a staging folder and resolve from the sliced regions."
  [^File source-file ^File source-root ^File root ^String images-path paths ^File directory]
  (let [try-loose (fn []
                    (coll/into-> paths {}
                      (map (fn [path]
                             [path {:source (import-image-file source-root root images-path path)
                                    :target (project-file directory path)}]))))]
    (try
      {:image-files (try-loose) :staging nil :warnings []}
      (catch Exception loose-err
        (if-let [atlas-file (discover-spine-atlas source-file)]
          (let [staging (fs/create-temp-directory! "spine-atlas-slice-")
                {:keys [region-files]} (try (atlas/slice-spine-atlas! atlas-file staging)
                                            (catch Exception e
                                              (fs/delete-directory! staging {:fail :silently})
                                              (throw e)))]
            (try
              (let [resolved
                    (coll/into-> paths {}
                      (map (fn [path]
                             (let [stem (string/replace path #"(?i)\.png$" "")
                                   sliced (or (get region-files stem)
                                              (get region-files path)
                                              (let [f (project-file staging path)] (when (.isFile f) f)))
                                   src (or (when sliced (validate-png! sliced))
                                           (import-image-file source-root root images-path path))]
                               [path {:source src :target (project-file directory path)}]))))]
                {:image-files resolved
                 :staging staging
                 :warnings [(str "Auto-sliced companion Spine atlas: " (.getName atlas-file))]})
              (catch Exception e
                (fs/delete-directory! staging {:fail :silently})
                (throw e))))
          (throw loose-err))))))

(defn- read-spine-source-impl!
  "Read Spine JSON and copy PNG/audio dependencies into fresh project folders.
  Returns {:document doc :warnings [...] :files [File ...]}. Existing assets
  are never overwritten. Check all paths and images before copying."
  [file project-root source]
  (let [{upgraded-source :source upgrade-warnings :warnings} (upgrade/upgrade-spine-json source)
        source upgraded-source
        file (.getCanonicalFile (io/file file))
        root (.getCanonicalFile (io/file project-root))
        source-root (.getParentFile file)
        references (image-references source)
        images-path (get-in source ["skeleton" "images"] "")
        stem (-> (.getName file) (string/replace #"\.[^.]+$" "") (string/replace #"[^\p{L}\p{N}_-]" "_"))
        directory (available-asset-directory root stem "images")
        paths (coll/into-> references #{} (map :png-path))
        {:keys [image-files staging] atlas-warnings :warnings}
        (resolve-import-images file source-root root images-path paths directory)]
    (try
      (let [audio (audio-import-plan source-root root stem source)
            files (into (vec (coll/vals image-files)) (coll/vals (:files audio)))
            source (reduce (fn [source {:keys [key-path base-path]}]
                             (let [base-png (if (string/ends-with? (string/lower-case base-path) ".png") base-path (str base-path ".png"))
                                   target-path (project-path root (project-file directory base-png))]
                               (assoc-in source key-path (subs target-path 1 (- (count target-path) 4)))))
                           (assoc-in (:source audio) ["skeleton" "images"] "")
                           references)
            document (data/import-spine-json (json/write-str source :escape-slash false))
            all-warnings (into (into (into (vec (:warnings document)) upgrade-warnings) atlas-warnings) (:warnings audio))
            document (cond-> (assoc document :warnings all-warnings)
                       (:project-relative audio) (assoc :audio-project-relative true))
            document (if-not (= "Imported skeleton" (:name document)) document (assoc document :name stem))]
        (try
          (run! (fn [{:keys [source target]}]
                  (fs/create-parent-directories! target)
                  (Files/copy (.toPath ^File source) (.toPath ^File target) ^CopyOption/1 (make-array CopyOption 0)))
                files)
          {:document document :warnings (get document :warnings []) :files (mapv :target files)}
          (catch Exception exception
            (doseq [^File directory [directory (:directory audio)] :when (.exists directory)]
              (fs/delete-directory! directory {:fail :silently}))
            (throw exception))))
      (finally
        (when (and staging (.exists ^File staging))
          (fs/delete-directory! staging {:fail :silently}))))))

(defn read-spine-source!
  "Import a JSON source whose image directory is relative to its source file."
  [file project-root source]
  (doseq [field ["images" "audio"]
          :let [directory (get-in source ["skeleton" field] "")]]
    (when (or (.isAbsolute (io/file directory)) (string/includes? directory "\\"))
      (throw (ex-info "Spine asset directories must be relative to the JSON file." {:field field :directory directory}))))
  (read-spine-source-impl! file project-root source))

(defn read-spine-file!
  "Import a JSON interchange file. Native project conversion calls
  read-spine-source! with the original .spine path as the image-path origin."
  [file project-root]
  (read-spine-source! file project-root (json/read-str (slurp file))))

(defn read-skel-file!
  "Decode a Spine 4.2 binary (.skel) file and import its skeleton, animations
  and companion PNG/audio dependencies into the project."
  [file project-root]
  (let [raw (Files/readAllBytes (.toPath (io/file file)))
        source (skel/decode-skel raw)]
    (read-spine-source-impl! file project-root source)))

(defn read-native-skeleton!
  "Import the selected skeleton while retaining its native project's other
  skeletons for Save As. The native source and its PNGs are never modified."
  [file project-root skeletons selected-name]
  (let [selected (coll/first-where #(= selected-name (:name %)) skeletons)]
    (when-not selected
      (throw (ex-info "Select a skeleton from the native project." {:skeleton selected-name})))
    ;; Native projects can reference an absolute image root on another volume.
    ;; Keep attachment paths relative and contained, but do not relativize roots
    ;; across Windows drive letters.
    (let [result (read-spine-source-impl! file project-root (:source selected))]
      (update result :document assoc
              :name selected-name
              :native-project {:file (.getCanonicalPath (io/file file))
                               :selected selected-name
                               :skeletons (mapv (fn [{:keys [name source]}]
                                                  {:name name :source-json (json/write-str source :escape-slash false)})
                                                skeletons)}))))

(defn read-independent-project!
  "Decode a supported native project locally. Unsupported object graphs fail
  before PNGs are copied, and never fall back to an installed Spine process."
  [file]
  (let [packed (Files/readAllBytes (.toPath (io/file file)))
        graph (native/decode-graph (native/decode packed))
        skeletons (native/graph-skeletons graph)]
    {:packed (.encodeToString (Base64/getEncoder) packed)
     :skeletons (mapv (fn [index skeleton] {:name (:name skeleton) :source (native/to-spine-json graph index)})
                      (range (count skeletons)) skeletons)}))

(defn read-independent-skeleton!
  [file project-root project selected-name]
  (let [result (read-native-skeleton! file project-root (:skeletons project) selected-name)
        index (reduce-kv (fn [_ index skeleton] (when (= selected-name (:name skeleton)) (reduced index))) nil (:skeletons project))]
    (update-in result [:document :native-project] assoc
               :codec "independent-4.2.43" :packed (:packed project) :selected-index index)))

(defn native-audio-root
  "Resolve native audio roots, preserving unarchived source directories."
  [document project-root source]
  (let [audio (io/file (get-in source ["skeleton" "audio"] "./audio"))
        source-file (get-in document [:native-project :file])
        root (if (and source-file (not (:audio-project-relative document)))
               (.getParentFile (.getCanonicalFile (io/file source-file)))
               (io/file project-root))]
    (.getCanonicalFile (if (.isAbsolute audio) audio (io/file root (str audio))))))

(defn write-independent-project!
  "Encode the edited skeleton into its preserved native graph without Spine.
  Save As never replaces an original or an existing destination."
  [document project-root target]
  (when (string/starts-with? (get-in (json/read-str (or (:spine-source document) "{}")) ["skeleton" "spine"] "") "4.3.")
    (throw (ex-info "Spine 4.3 projects must be saved with the matching Spine CLI, not the 4.2 codec." {})))
  (let [target (.getCanonicalFile (io/file target))
        _ (when (or (.exists target) (not (string/ends-with? (string/lower-case (.getName target)) ".spine")))
            (throw (ex-info "Choose a new .spine file. Existing projects are not overwritten." {:file (str target)})))
        source (assoc-in (json/read-str (data/export-spine-json document)) ["skeleton" "images"]
                         (string/replace (.getCanonicalPath (io/file project-root)) "\\" "/"))
        metadata (:native-project document)
        source (assoc-in source ["skeleton" "audio"]
                         (string/replace (.getPath ^File (native-audio-root document project-root source)) "\\\\" "/"))
        graph (if (= "independent-4.2.43" (:codec metadata))
                (let [graph (native/decode-graph (native/decode (.decode (Base64/getDecoder) ^String (:packed metadata))))
                      directory (.getParentFile (.getCanonicalFile (io/file (:file metadata))))
                      graph (reduce-kv
                              (fn [graph index skeleton]
                                (let [fields (:data (native/graph-node graph (:reference skeleton)))
                                      resolve-directory (fn [field]
                                                          (let [value (:data (native/graph-node graph (get fields field)))
                                                                file (io/file value)]
                                                            (string/replace (.getCanonicalPath (if (.isAbsolute file) file (io/file directory value))) "\\" "/")))]
                                  (native/relocate-skeleton-directories graph index (resolve-directory 3) (resolve-directory 34))))
                              graph (native/graph-skeletons graph))]
                  (native/update-skeleton graph (:selected-index metadata) source))
                (native/from-skeletons
                  (if-not metadata
                    [{:name (:name document) :source source}]
                    (mapv (fn [skeleton]
                            (if (= (:selected metadata) (:name skeleton))
                              {:name (:name document) :source source}
                              (let [original (json/read-str (:source-json skeleton))
                                    images (io/file (get-in original ["skeleton" "images"] ""))
                                    directory (.getParentFile (io/file (:file metadata)))
                                    images (if (.isAbsolute images) images (io/file directory (str images)))
                                    audio (io/file (get-in original ["skeleton" "audio"] "./audio"))
                                    audio (if (.isAbsolute audio) audio (io/file directory (str audio)))]
                                {:name (:name skeleton)
                                 :source (-> original
                                             (assoc-in ["skeleton" "images"] (string/replace (.getCanonicalPath images) "\\" "/"))
                                             (assoc-in ["skeleton" "audio"] (string/replace (.getCanonicalPath audio) "\\" "/")))})))
                          (:skeletons metadata)))))
        packed (native/encode-graph graph)]
    (fs/create-parent-directories! target)
    (let [staging (Files/createTempFile (.toPath (.getParentFile target)) ".spine-save-" ".tmp"
                                        (make-array java.nio.file.attribute.FileAttribute 0))]
      (try
        (Files/write staging ^bytes packed ^OpenOption/1 (make-array OpenOption 0))
        (Files/move staging (.toPath target) ^CopyOption/1 (make-array CopyOption 0))
        target
        (finally (Files/deleteIfExists staging))))))

(defn write-native-project!
  "Save As through the installed Spine bridge. Other skeletons from an opened
  project are retained. Native project-only settings are not roundtrip-safe."
  [document project-root target config]
  (let [source (json/read-str (data/export-spine-json document))
        source (-> source
                   (assoc-in ["skeleton" "images"] (string/replace (.getCanonicalPath (io/file project-root)) "\\" "/"))
                   (assoc-in ["skeleton" "audio"] (string/replace (.getCanonicalPath (io/file project-root)) "\\" "/")))
        native (:native-project document)
        source-directory (some-> (:file native) io/file .getParentFile)
        skeletons (if-not native
                    [{:name (:name document) :source source}]
                    (mapv (fn [skeleton]
                            (if (= (:selected native) (:name skeleton))
                              {:name (:name document) :source source}
                              (let [original (json/read-str (:source-json skeleton))
                                    images (io/file (get-in original ["skeleton" "images"] ""))
                                    images (if (.isAbsolute images) images (io/file source-directory (str images)))]
                                {:name (:name skeleton)
                                 :source (assoc-in original ["skeleton" "images"]
                                                   (string/replace (.getCanonicalPath images) "\\" "/"))})))
                          (:skeletons native)))]
    (spine/write-project! skeletons target config)))

(defn export-compatibility
  "Report target differences before opening a save dialog or writing files."
  [document]
  (let [document (data/validate-document document)
        ;; The preview warning only depends on two-color slot data. Exporting
        ;; every mesh and animation here makes mouse release unnecessarily slow.
        source (if-let [text (:spine-source document)] (json/read-str text) {})
        slot-ids (mapv :id (:slots document))
        two-color (or (coll/any? :dark-color (:slots document))
                      (coll/any? (fn [animation]
                                   (coll/any? #(or (get % "rgba2") (get % "rgb2"))
                                              (coll/vals (select-keys (get-in source ["animations" (:id animation) "slots"]) slot-ids))))
                                 (:animations document)))]
    (cond-> []
      two-color (conj {:target :defold :severity :warning :code :default-material-dark}))))

(defn texture-inventory
  "All skins and sequence frames, deduplicated; reads PNG headers only."
  [document project-root]
  (let [root (.getCanonicalFile (io/file project-root))
        images (coll/into-> (image-references (json/read-str (data/export-spine-json document))) (sorted-set) (map :png-path))]
    (mapv (fn [path]
            {:path path :size (textures/image-size (project-file root path))}) images)))

(defn- two-color-vp-source []
  (str "#version 140\n\n"
       "in highp vec4 position;\n"
       "in mediump vec2 texcoord0;\n"
       "in lowp vec4 color;\n"
       "in lowp vec3 darkcolor;\n\n"
       "out mediump vec2 var_texcoord0;\n"
       "out lowp vec4 var_color;\n"
       "out lowp vec3 var_darkcolor;\n\n"
       "uniform vs_uniforms\n"
       "{\n"
       "    highp mat4 view_proj;\n"
       "};\n\n"
       "void main()\n"
       "{\n"
       "    gl_Position = view_proj * vec4(position.xyz, 1.0);\n"
       "    var_texcoord0 = texcoord0;\n"
       "    var_color = color;\n"
       "    var_darkcolor = darkcolor;\n"
       "}\n"))

(defn- two-color-fp-source []
  (str "#version 140\n\n"
       "in mediump vec2 var_texcoord0;\n"
       "in lowp vec4 var_color;\n"
       "in lowp vec3 var_darkcolor;\n\n"
       "out vec4 out_fragColor;\n\n"
       "uniform mediump sampler2D texture_sampler;\n"
       "uniform fs_uniforms\n"
       "{\n"
       "    mediump vec4 tint;\n"
       "    mediump vec4 tint_offset;\n"
       "};\n\n"
       "void main()\n"
       "{\n"
       "    mediump vec4 tex = texture(texture_sampler, var_texcoord0.xy);\n"
       "    mediump vec4 light = var_color * tint;\n"
       "    mediump float alpha = tex.a * light.a;\n"
       "    // Spine 4.2 two-color PMA tint plus optional DragonBones-style color offset.\n"
       "    mediump vec3 rgb = (tex.rgb * light.rgb + (vec3(tex.a) - tex.rgb) * var_darkcolor) * light.a + tint_offset.rgb * alpha;\n"
       "    out_fragColor = vec4(rgb, alpha);\n"
       "}\n"))

(defn- two-color-material-source [vp-path fp-path]
  (str "name: \"spine_tint_black\"\n"
       "tags: \"tile\"\n"
       "vertex_program: " (pr-str vp-path) "\n"
       "fragment_program: " (pr-str fp-path) "\n"
       "vertex_space: VERTEX_SPACE_WORLD\n"
       "vertex_constants {\n"
       "  name: \"view_proj\"\n"
       "  type: CONSTANT_TYPE_VIEWPROJ\n"
       "}\n"
       "fragment_constants {\n"
       "  name: \"tint\"\n"
       "  type: CONSTANT_TYPE_USER\n"
       "  value { x: 1.0 y: 1.0 z: 1.0 w: 1.0 }\n"
       "}\n"
       "fragment_constants {\n"
       "  name: \"tint_offset\"\n"
       "  type: CONSTANT_TYPE_USER\n"
       "  value { x: 0.0 y: 0.0 z: 0.0 w: 0.0 }\n"
       "}\n"
       "samplers {\n"
       "  name: \"texture_sampler\"\n"
       "  wrap_u: WRAP_MODE_CLAMP_TO_EDGE\n"
       "  wrap_v: WRAP_MODE_CLAMP_TO_EDGE\n"
       "  filter_min: FILTER_MODE_MIN_DEFAULT\n"
       "  filter_mag: FILTER_MODE_MAG_DEFAULT\n"
       "  max_anisotropy: 1.0\n"
       "}\n"
       "max_page_count: 0\n"))

(defn- lua-quote [value]
  (str "\"" (-> (str value) (string/replace "\\" "\\\\") (string/replace "\"" "\\\"") (string/replace "\n" "\\n")) "\""))

(defn- runtime-helper-lua [source]
  (let [slot-bones (into {} (map (fn [s] [(get s "name") (get s "bone")])) (get source "slots" []))
        points (coll/into-> (get source "skins" []) []
                 (mapcat (fn [skin]
                           (coll/into-> (get skin "attachments" {}) []
                             (mapcat (fn [[s-name att-map]]
                                       (coll/into-> att-map []
                                         (keep (fn [[a-name att]]
                                                 (when (= "point" (get att "type"))
                                                   {:name a-name :slot s-name :bone (get slot-bones s-name "root")
                                                    :x (double (get att "x" 0.0)) :y (double (get att "y" 0.0))
                                                    :rotation (double (get att "rotation" 0.0))}))))))))))
        boxes (coll/into-> (get source "skins" []) []
                (mapcat (fn [skin]
                          (coll/into-> (get skin "attachments" {}) []
                            (mapcat (fn [[s-name att-map]]
                                      (coll/into-> att-map []
                                        (keep (fn [[a-name att]]
                                                (when (= "boundingbox" (get att "type"))
                                                  {:name a-name :slot s-name :bone (get slot-bones s-name "root")
                                                   :vertices (vec (get att "vertices" []))}))))))))))
        events (get source "events" {})]
    (str "-- Auto-generated Spine runtime companion module (Point, BoundingBox & Event Audio helpers).\n"
         "local M = {}\n\n"
         "M.EVENTS = {\n"
         (coll/join-to-string
           "\n"
           (mapv (fn [[ev-name ev]]
                   (str "  [" (lua-quote ev-name) "] = { audio = "
                        (if-let [a (get ev "audio")] (lua-quote a) "nil")
                        ", volume = " (double (get ev "volume" 1.0))
                        ", balance = " (double (get ev "balance" 0.0))
                        ", int = " (int (get ev "int" 0))
                        ", float = " (double (get ev "float" 0.0))
                        ", string = " (lua-quote (get ev "string" "")) " },"))
                 (sort-by key events)))
         "\n}\n\n"
         "M.POINTS = {\n"
         (coll/join-to-string
           "\n"
           (mapv (fn [{:keys [name slot bone x y rotation]}]
                   (str "  [" (lua-quote name) "] = { slot = " (lua-quote slot)
                        ", bone = " (lua-quote bone)
                        ", x = " x ", y = " y ", rotation = " rotation " },"))
                 points))
         "\n}\n\n"
         "M.BOUNDING_BOXES = {\n"
         (coll/join-to-string
           "\n"
           (mapv (fn [{:keys [name slot bone vertices]}]
                   (str "  [" (lua-quote name) "] = { slot = " (lua-quote slot)
                        ", bone = " (lua-quote bone)
                        ", vertices = { " (coll/join-to-string ", " vertices) " } },"))
                 boxes))
         "\n}\n\n"
         "function M.dispatch_event(message, sound_map)\n"
         "  for name, def in pairs(M.EVENTS) do\n"
         "    if message.event_id == hash(name) then\n"
         "      local target = sound_map and (sound_map[name] or (def.audio and sound_map[def.audio]))\n"
         "      if target and sound then\n"
         "        sound.play(target, { gain = def.volume or 1.0, pan = def.balance or 0.0 })\n"
         "      end\n"
         "      return name, def\n"
         "    end\n"
         "  end\n"
         "  return nil, nil\n"
         "end\n\n"
         "function M.get_point_world(model_url, point_name)\n"
         "  local pt = M.POINTS[point_name]\n"
         "  if not pt then return nil, nil end\n"
         "  local bone_go = spine.get_go(model_url, pt.bone)\n"
         "  local pos = go.get_world_position(bone_go)\n"
         "  local rot = go.get_world_rotation(bone_go)\n"
         "  local scale = go.get_world_scale(bone_go)\n"
         "  local offset = vmath.rotate(rot, vmath.vector3(pt.x * scale.x, pt.y * scale.y, 0))\n"
         "  local world_pos = pos + offset\n"
         "  local world_rot = rot * vmath.quat_rotation_z(math.rad(pt.rotation))\n"
         "  return world_pos, world_rot\n"
         "end\n\n"
         "function M.point_in_polygon(px, py, poly)\n"
         "  local inside = false\n"
         "  local n = #poly\n"
         "  local j = n - 1\n"
         "  for i = 1, n, 2 do\n"
         "    local xi, yi = poly[i], poly[i + 1]\n"
         "    local xj, yj = poly[j], poly[j + 1]\n"
         "    if ((yi > py) ~= (yj > py)) and (px < (xj - xi) * (py - yi) / ((yj - yi) + 1e-9) + xi) then\n"
         "      inside = not inside\n"
         "    end\n"
         "    j = i\n"
         "  end\n"
         "  return inside\n"
         "end\n\n"
         "function M.get_bounding_box_world(model_url, box_name)\n"
         "  local box = M.BOUNDING_BOXES[box_name]\n"
         "  if not box then return nil end\n"
         "  local bone_go = spine.get_go(model_url, box.bone)\n"
         "  local pos = go.get_world_position(bone_go)\n"
         "  local rot = go.get_world_rotation(bone_go)\n"
         "  local scale = go.get_world_scale(bone_go)\n"
         "  local out = {}\n"
         "  local verts = box.vertices\n"
         "  for i = 1, #verts, 2 do\n"
         "    local p = pos + vmath.rotate(rot, vmath.vector3(verts[i] * scale.x, verts[i + 1] * scale.y, 0))\n"
         "    out[#out + 1] = p.x\n"
         "    out[#out + 1] = p.y\n"
         "  end\n"
         "  return out\n"
         "end\n\n"
         "function M.hit_test_box(model_url, box_name, wx, wy)\n"
         "  local poly = M.get_bounding_box_world(model_url, box_name)\n"
         "  return poly ~= nil and M.point_in_polygon(wx, wy, poly)\n"
         "end\n\n"
         "return M\n")))

(def ^:private spine-pro-runtime-files
  ["ext.manifest"
   "README.md"
   "include/spine_pro_core.h"
   "src/spine_pro_core.cpp"
   "src/extension_spine_pro.cpp"
   "api/spine_pro.lua"
   "assets/spine_tint_black.material"
   "assets/spine_tint_black.vp"
   "assets/spine_tint_black.fp"
   "assets/gui_spine_tint_black.material"
   "assets/gui_spine_tint_black.vp"
   "assets/gui_spine_tint_black.fp"])

(defn install-spine-pro-runtime!
  "Copy the bundled defold-spine-pro companion C++ native extension into
  <project-root>/defold-spine-pro so games using extension-spine 4.10.2+ gain
  real-time Point, BoundingBox, Physics 4.2, track, constraint and dark-color APIs.
  Returns the vector of written java.io.File objects."
  [project-root]
  (let [root (.getCanonicalFile (io/file project-root))
        out-root (io/file root "defold-spine-pro")]
    (mapv (fn [rel]
            (let [res (io/resource (str "skeletal-runtime/defold-spine-pro/" rel))
                  target (io/file out-root rel)]
              (when-not res
                (throw (ex-info "Bundled defold-spine-pro runtime resource not found." {:resource rel})))
              (fs/create-parent-directories! target)
              (with-open [in (io/input-stream res)]
                (io/copy in target))
              target))
          spine-pro-runtime-files)))

(defn- spine-extension-dependency-warnings
  "Check game.project for extension-spine >= 4.10.2 when emitting defold-spine-pro."
  [^File root]
  (let [gp (io/file root "game.project")]
    (if-not (.isFile gp)
      []
      (let [text (slurp gp)
            match (re-find #"extension-spine/archive/refs/tags/(\d+)\.(\d+)\.(\d+)\.zip" text)]
        (cond
          (nil? match)
          ["game.project does not reference defold/extension-spine 4.10.2+. Add https://github.com/defold/extension-spine/archive/refs/tags/4.10.2.zip to project dependencies to build defold-spine-pro."]

          :else
          (let [[_ maj min pat] match
                ver [(Long/parseLong maj) (Long/parseLong min) (Long/parseLong pat)]]
            (if (neg? (compare ver [4 10 2]))
              [(str "game.project references extension-spine " maj "." min "." pat
                    "; upgrade to 4.10.2+ for verified ABI compatibility with defold-spine-pro.")]
              [])))))))

(defn export-project-with-options!
  "Write Spine runtime assets (.spinejson or binary .skel) plus matching Defold
  atlas, scene, model, optional two-color tint material/shaders, runtime Lua
  companion module, and optional defold-spine-pro C++ native extension inside the project."
  [document project-root target-dir options]
  (let [{:keys [format emit-two-color-material emit-runtime-helper emit-native-extension create-go-bones]
         :or {format :json emit-two-color-material false emit-runtime-helper false emit-native-extension false create-go-bones true}} options
        _ (when-not (contains? #{:json :skel} format)
            (throw (ex-info "Export format must be :json or :skel." {:format format})))
        root (.getCanonicalFile (io/file project-root))
        target (io/file target-dir)
        directory (.getCanonicalFile (if (.isAbsolute target) target (io/file root target-dir)))
        _ (when-not (.startsWith (.toPath directory) (.toPath root))
            (throw (ex-info "Export must stay inside the project." {:directory (str directory)})))
        stem (string/replace (:name document) #"[^\p{L}\p{N}_-]" "_")
        _ (when (string/blank? stem)
            (throw (ex-info "An export needs a nonempty document name." {})))
        source (runtime-export/for-runtime (data/export-spine-data document))
        spine-json (when (= :json format) (json/write-str source :escape-slash false))
        spine-skel (when (= :skel format) (skel/encode-spine-data source))
        references (image-references source)
        audio-warnings (project-audio-warnings root source)
        inherit-blend (coll/any? #(not= "normal" (get % "blend" "normal")) (get source "slots"))
        two-color (or (coll/any? #(get % "dark") (get source "slots"))
                      (coll/any? (fn [animation]
                                   (coll/any? #(or (get % "rgba2") (get % "rgb2")) (coll/vals (get animation "slots"))))
                                 (coll/vals (get source "animations"))))
        use-two-color-mat (boolean (and emit-two-color-material two-color))
        ext-warnings (if emit-native-extension (spine-extension-dependency-warnings root) [])
        warnings (cond-> (into audio-warnings ext-warnings)
                   (and two-color (not use-two-color-mat))
                   (conj "Two-color slot tint is preserved in Spine JSON, but the default Defold Spine material does not render dark channels. A runtime extension and material exposing two-color vertex data are required."))
        factor (textures/scale document)
        images (into (sorted-map) (map (juxt :path :png-path)) references)
        _ (run! #(validate-png! (project-file root %)) (coll/vals images))
        _ (when (zero? (count images))
            (throw (ex-info "Add at least one image attachment before exporting game resources." {})))
        derived (if (= 1.0 factor) {}
                    (coll/into-> (set (coll/vals images)) (sorted-map)
                      (map (fn [image]
                             [image (project-file directory (str stem "_textures/" image))]))))
        sources (set (mapv #(project-file root %) (coll/vals images)))
        _ (when (coll/any? sources (coll/vals derived))
            (throw (ex-info "Texture output would overwrite a source image. Choose another export directory." {})))
        data-ext (if (= :skel format) "skel" "spinejson")
        data-key (keyword data-ext)
        base-files (into {} (map (fn [extension] [(keyword extension) (project-file directory (str stem "." extension))]))
                         [data-ext "atlas" "spinescene" "spinemodel"])
        extra-files (cond-> {}
                      use-two-color-mat
                      (assoc :tint-material (project-file directory (str stem "_tint_black.material"))
                             :tint-vp (project-file directory (str stem "_tint_black.vp"))
                             :tint-fp (project-file directory (str stem "_tint_black.fp")))
                      emit-runtime-helper
                      (assoc :runtime-lua (project-file directory (str stem "_spine_runtime.lua"))))
        files (merge base-files extra-files)
        paths (into {} (map (fn [[k file]] [k (project-path root file)])) files)
        material-path (if use-two-color-mat
                        (:tint-material paths)
                        "/defold-spine/assets/spine.material")
        atlas (str (coll/join-to-string
                     (into []
                           (map (fn [[path image]]
                                  (str "animations {\n  id: " (pr-str path) "\n  images { image: " (pr-str (if-let [file (get derived image)] (project-path root file) (str "/" image))) " }\n  playback: PLAYBACK_ONCE_FORWARD\n  fps: 0\n}\n")))
                           images))
                   "extrude_borders: 2\ninner_padding: 2\n")
        text-contents (cond-> {:atlas atlas
                               :spinescene (str "spine_json: " (pr-str (get paths data-key)) "\natlas: " (pr-str (:atlas paths)) "\n")
                               :spinemodel (str "spine_scene: " (pr-str (:spinescene paths)) "\ndefault_animation: " (pr-str (or (:id (first (:animations document))) ""))
                                                "\nskin: " (pr-str (let [skin (get document :active-skin "default")] (if (= "default" skin) "" skin)))
                                                "\nmaterial: " (pr-str material-path)
                                                "\ncreate_go_bones: " (if create-go-bones "true" "false") "\n"
                                                (when inherit-blend "blend_mode: BLEND_MODE_INHERIT\n"))}
                        (= :json format) (assoc :spinejson spine-json)
                        use-two-color-mat (assoc :tint-vp (two-color-vp-source)
                                                 :tint-fp (two-color-fp-source)
                                                 :tint-material (two-color-material-source (:tint-vp paths) (:tint-fp paths)))
                        emit-runtime-helper (assoc :runtime-lua (runtime-helper-lua source)))]
    ;; Resolve every target and validate every image before touching outputs.
    (run! (fn [[image file]] (textures/write-scaled! (project-file root image) file factor)) derived)
    (when (= :skel format)
      (let [^File skel-file (:skel files)]
        (fs/create-parent-directories! skel-file)
        (Files/write (.toPath skel-file) ^bytes spine-skel ^OpenOption/1 (make-array OpenOption 0))))
    (run! (fn [[k content]]
            (let [^File file (get files k)]
              (fs/create-parent-directories! file)
              (spit file content)))
          text-contents)
    (let [native-files (if emit-native-extension
                         (install-spine-pro-runtime! root)
                         [])]
      (assoc paths
        :format format
        :warnings warnings
        :texture-scale factor
        :texture-files (vec (coll/vals derived))
        :native-extension-files native-files
        :files (into (into (mapv files [data-key :atlas :spinescene :spinemodel])
                           (keep files [:tint-material :tint-vp :tint-fp :runtime-lua]))
                     native-files)))))

(defn export-nested-collection!
  "Emit a Defold .collection prefab and attachment binder .script that mounts
  child .spinemodel game objects onto parent skeleton bones (DragonBones nested
  armature parity). nested-attachments is a vector of
  {:id string :bone string :spinemodel project-path :position [x y z] :scale [x y z]}."
  [project-root target-dir stem parent-spinemodel-path nested-attachments]
  (let [root (.getCanonicalFile (io/file project-root))
        target (io/file target-dir)
        directory (.getCanonicalFile (if (.isAbsolute target) target (io/file root target-dir)))
        _ (when-not (.startsWith (.toPath directory) (.toPath root))
            (throw (ex-info "Nested collection export must stay inside the project." {:directory (str directory)})))
        script-file (project-file directory (str stem "_nested_binder.script"))
        coll-file (project-file directory (str stem "_nested.collection"))
        script-path (project-path root script-file)
        script-src
        (str "-- Auto-generated nested armature bone-parenting binder.\n"
             "local ATTACHMENTS = {\n"
             (coll/join-to-string
               ""
               (mapv (fn [{:keys [id bone]}]
                       (str "  { child = " (pr-str (str "/" id)) ", bone = " (pr-str bone) " },\n"))
                     nested-attachments))
             "}\n\n"
             "function init(self)\n"
             "  for _, entry in ipairs(ATTACHMENTS) do\n"
             "    local bone_go = spine.get_go(\"#spinemodel\", entry.bone)\n"
             "    if bone_go then\n"
             "      msg.post(entry.child, \"set_parent\", { parent_id = bone_go, keep_world_transform = 0 })\n"
             "    end\n"
             "  end\n"
             "end\n")
        coll-src
        (str "name: " (pr-str stem) "\n"
             "embedded_instances {\n"
             "  id: \"root_armature\"\n"
             "  data: \"components {\\n  id: \\\"spinemodel\\\"\\n  component: \\\"" parent-spinemodel-path "\\\"\\n}\\n"
             "components {\\n  id: \\\"nested_binder\\\"\\n  component: \\\"" script-path "\\\"\\n}\\n\"\n"
             "}\n"
             (coll/join-to-string
               ""
               (mapv (fn [{:keys [id spinemodel position scale] :or {position [0 0 0] scale [1 1 1]}}]
                       (let [[px py pz] position
                             [sx sy sz] scale]
                         (str "embedded_instances {\n"
                              "  id: " (pr-str id) "\n"
                              "  data: \"components {\\n  id: \\\"spinemodel\\\"\\n  component: \\\"" spinemodel "\\\"\\n}\\n\"\n"
                              "  position { x: " (double px) " y: " (double py) " z: " (double pz) " }\n"
                              "  scale3 { x: " (double sx) " y: " (double sy) " z: " (double sz) " }\n"
                              "}\n")))
                     nested-attachments)))]
    (fs/create-parent-directories! script-file)
    (spit script-file script-src)
    (spit coll-file coll-src)
    {:collection (project-path root coll-file)
     :script script-path
     :files [coll-file script-file]}))

(defn export-workspace-batch!
  "Batch export every skeleton in a multi-skeleton workspace document into
  target-dir using the same export options. Only installs defold-spine-pro once."
  [workspace-document project-root target-dir options]
  (let [entries ((requiring-resolve 'editor.skeletal-animation-project/documents) workspace-document)
        results (vec (map-indexed
                       (fn [idx {:keys [document]}]
                         (export-project-with-options!
                           document project-root target-dir
                           (if (zero? idx)
                             options
                             (assoc options :emit-native-extension false))))
                       entries))]
    {:count (count results)
     :exports results
     :warnings (vec (distinct (mapcat :warnings results)))
     :files (vec (distinct (mapcat :files results)))}))

(defn export-project!
  "Write a .spinejson plus matching Defold atlas, scene and model inside the
  project. Returns their project paths and absolute File objects. Requires the
  Spine extension when these exported resources are built by the game."
  [document project-root target-dir]
  (export-project-with-options! document project-root target-dir {:format :json}))
