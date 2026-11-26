(ns aspen-to-pid.frontend.json-viewer
  "以树形和原文视图展示导入的工艺 JSON 结构与数据值。"
  (:require [reagent.core :as r]
            [re-frame.core :as rf]))

(defonce ^:private view-mode (r/atom :tree))

(def ^:private child-limit 500)

(defn- key-text [k] (if (keyword? k) (name k) (str k)))

(defn- scalar-text [value]
  (cond (nil? value) "null"
        (string? value) value
        (keyword? value) (name value)
        :else (str value)))

(declare tree-node)

(defn- children-of [value]
  (if (map? value) (seq value) (map-indexed vector value)))

(defn- tree-node [node-key value open?]
  (if (or (map? value) (sequential? value))
    [:details.json-node (cond-> {} open? (assoc :open true))
     [:summary [:span.json-key (key-text node-key)]
      [:span.json-badge (if (map? value) (str (count value) " 个字段") (str (count value) " 项"))]]
     [:div.json-children
      (let [children (children-of value)
            shown (take child-limit children)]
        (concat (map (fn [[k v]] ^{:key (key-text k)} [tree-node k v false]) shown)
                (when (< (count shown) (count children))
                  [[:p.json-more {:key :more}
                    (str "已省略 " (- (count children) (count shown)) " 项，请切换原文视图查看完整数据。")]])))]]
    [:div.json-leaf
     [:span.json-key (key-text node-key)]
     [:code.json-value (scalar-text value)]]))

(defn panel
  "展示当前工艺 JSON 的树形结构或原文，与下载内容一致。"
  [db]
  (let [case (:case db)]
    [:section.storage-panel.json-viewer
     [:div.section-heading
      [:div [:h2 "数据查看"]
       [:p "当前导入工艺 JSON 的结构与数据值，与“下载工艺 JSON”内容一致；画布位置和手工折点不在其中。"]]]
     (if (nil? case)
       [:p.hint "尚未导入工艺数据；请先导入 JSON、导入运行结果或选择内置案例。"]
       [:div
        [:div.form-actions
         [:button {:class (when (= :tree @view-mode) "review-selected")
                   :aria-pressed (= :tree @view-mode)
                   :on-click #(reset! view-mode :tree)} "树形视图"]
         [:button {:class (when (= :raw @view-mode) "review-selected")
                   :aria-pressed (= :raw @view-mode)
                   :on-click #(reset! view-mode :raw)} "JSON 原文"]
         [:button {:on-click #(rf/dispatch [:download-case])} "下载工艺 JSON"]]
        [:div.json-meta
         [:span (str "来源：" (or (get-in case [:provenance :origin]) "—"))]
         [:span (str "数据版本：" (or (:schema_version case) "—"))]
         [:span (str "设备 " (count (:units case)) " 台 · 物流 " (count (:streams case)) " 条")]]
        (if (= :raw @view-mode)
          [:pre.json-raw (js/JSON.stringify (clj->js case) nil 2)]
          [:div.json-tree {:role "tree"}
           (map (fn [[k v]] ^{:key (key-text k)} [tree-node k v true])
                (sort-by (comp key-text key) case))])])]))
