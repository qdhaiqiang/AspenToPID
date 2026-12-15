(ns aspen-to-pid.frontend.sheet-frame
  "绘制 Web 图纸边框、图签和来源信息；不是规范符合性证明。"
  (:require [clojure.string :as str]
            ["./review-frame.js" :as review-frame]))

(defn- shown [value]
  (if (and (string? value) (not (str/blank? value))) value "待填写"))

(defn- info [sheet]
  (let [snapshot (:snapshot sheet)]
    (review-frame/sheetInfo #js {:title (:title sheet)}
                            #js {:title (get-in snapshot [:case :title])
                                 :provenance #js {:origin (get-in snapshot [:case :provenance :origin])}}
                            #js {:format (get-in snapshot [:input_source :format])})))

(defn header [book sheet]
  [:div.sheet-header
   [:span (shown (get-in book [:project :company]))]
   [:span (shown (get-in book [:project :project_name]))]
   [:span (str "专业：" (shown (get-in book [:project :discipline])))]
   [:span.sheet-draft {:data-review-status true} (.-status (info sheet))]])

(defn footer [book sheet]
  (let [sheets (:sheets book)
        index (some (fn [[i item]] (when (= (:id item) (:id sheet)) (inc i))) (map-indexed vector sheets))]
    [:div.sheet-footer
     [:div.sheet-notes
      [:strong "图纸说明"]
      [:span (shown (:description sheet))]
      [:small "来源：" [:span {:data-review-source true} (shown (.-source (info sheet)))] " · 示意图 · 不用于施工"]]
     [:div.sheet-titleblock
      [:div.sheet-title-row
       [:div.sheet-title-main [:small "项目 / 图名"]
        [:strong (shown (get-in book [:project :project_name]))]
        [:span {:data-review-title true} (shown (.-title (info sheet)))]]
       [:div.sheet-title-kind [:small "图种"] [:strong (if (= "pid" (:kind sheet)) "P&ID" "PFD")]]]
      [:div.sheet-meta-row
       [:div [:small "图号"] [:span (shown (:drawing_number sheet))]]
       [:div [:small "项目编号"] [:span (shown (get-in book [:project :project_number]))]]
       [:div [:small "版本"] [:span (shown (:revision sheet))]]
       [:div [:small "比例"] [:span (shown (:scale sheet))]]
       [:div [:small "图页"] [:span (if index (str index " / " (count sheets)) "待填写")]]]
      [:div.sheet-meta-row
       [:div [:small "设计单位"] [:span (shown (get-in book [:project :company]))]]
       [:div [:small "业主"] [:span (shown (get-in book [:project :client]))]]
       [:div [:small "绘制"] [:span (shown (:drawn_by sheet))]]
       [:div [:small "校核 / 审核"] [:span (str (shown (:checked_by sheet)) " / " (shown (:approved_by sheet)))]]
       [:div [:small "日期"] [:span (shown (:date sheet))]]]]]))
