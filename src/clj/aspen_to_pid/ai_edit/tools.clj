(ns aspen-to-pid.ai-edit.tools
  "Only bounded, typed observations leave the host. No model-supplied paths."
  (:require [aspen-to-pid.distillation-knowledge :as rules]
            [clojure.string :as str]))

(def kinds #{"rename" "symbol" "instrument" "valve" "bind" "unknown" "tag" "move"
             "control" "signal" "geometry" "route" "preserve"})
(defn- summary [x] (select-keys x ["id" "tag" "name" "type" "kind" "status" "symbol_code" "stream_id"]))
(defn- bounded [xs] {:ok true :data (vec (take 20 xs)) :truncated (boolean (seq (drop 20 xs)))})
(defn- matches? [q x]
  (some #(and (seq %) (or (= q (str/lower-case %))
                          (and (>= (count q) 2) (str/includes? (str/lower-case %) q))))
        (map x ["id" "name" "tag"])))

(defn invoke [{:keys [snapshot selection catalog clauses]} seen tool args]
  (let [model (get snapshot "case")
        streams (get model "streams")
        items (get-in snapshot ["pid" "items"])
        objects (concat (get model "units") (get model "junctions") streams items)
        id (get args "target")
        obj (some #(when (= id (get % "id")) %) objects)
        related (filter #(or (= id (get % "id")) (= id (get-in % ["from" "unit_id"]))
                             (= id (get-in % ["to" "unit_id"]))
                             (= id (get-in % ["from" "junction_id"])) (= id (get-in % ["to" "junction_id"]))) streams)
        ids (set (map #(get % "id") related))
        controls (filter #(if-let [unit (get-in % ["equipment_anchor" "unit_id"])]
                            (= unit id) (or (= id (get % "id")) (ids (get % "stream_id")))) items)
        refs (set (map #(get % "id") controls))]
    (cond
      (= tool "preview_changes")
      (let [entries (get args "actions")]
        (if (and (contains? seen "resolve_target") (vector? entries) (= (count entries) (count clauses))
                 (every? #(and (map? %) (= #{"kind" "target"} (set (keys %)))
                               (kinds (get % "kind"))
                               (or (= "" (get % "target")) (some (fn [x] (= (get x "id") (get % "target"))) objects))) entries))
          {:ok true :data "已收取分类建议，停止调用。工程动作由宿主核对。"}
          {:ok false :error "先查询对象，按原分句数量提交合法分类，无法确定的目标用空字符串。"}))
      (not (and (string? id) (<= (count id) 120))) {:ok false :error "invalid_target"}
      (= tool "resolve_target")
      (let [q (str/lower-case (str/trim id))
            hits (if (seq q) (filter #(matches? q %) objects)
                     (filter #(= (get selection "id") (get % "id")) objects))]
        (bounded (map summary hits)))
      (nil? obj) {:ok false :error "unknown_target"}
      :else
      (case tool
        "get_neighborhood" (bounded (map #(select-keys % ["id" "tag" "from" "to"]) related))
        "list_controls" (bounded (concat (map summary controls)
                                          (for [s (get-in snapshot ["pid" "signals"])
                                                :when (or (refs (get s "source_id")) (refs (get s "target_id")))]
                                            (select-keys s ["source_id" "target_id" "state"]))))
        "find_symbols" (bounded (map summary (filter #(= (get obj "type") (get % "kind")) catalog)))
        "lookup_rules" {:ok true :revision rules/revision
                        :issues (vec (take 8 (filter #(str/starts-with? (:entity %) (str id "/")) (rules/check model))))}
        {:ok false :error "unregistered_tool"}))))
