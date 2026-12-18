(ns aspen-to-pid.frontend.review
  (:require [aspen-to-pid.distillation-review :as review]
            [aspen-to-pid.professional-review :as pro]
            [aspen-to-pid.frontend.specialty :as specialty]
            [aspen-to-pid.sheet-snapshot :as sheet-snapshot]
            [aspen-to-pid.frontend.engineering-library :as library]
            ["./legacy-model-guard.js" :as legacy]
            [clojure.string :as str]
            [reagent.core :as r]
            [re-frame.core :as rf]))

(def labels {"pass" "字段通过" "missing" "待补" "manual" "人工核查" "disabled" "停用"
             "candidate" "条件匹配" "excluded" "排除" "conflict" "冲突"})
(defn- badge [status] [:span.er-status {:class status} (labels status)])

(defn results [{:keys [version checks kind profile] :as result} frozen?]
  [:div.er-results
   [specialty/metrics result]
   (when frozen? [specialty/ledger result nil])
   [:p.hint (str (if (= "pid" kind) "P&ID" "PFD") " · 初筛 " version " · "
                 (count (filter #(= "blocker" (:severity %)) checks)) " 项初筛阻断 · 完整门禁见保存版本，实际图面与外部清单另审。")]
   (when (and frozen? (:actor profile))
     [:p (str (:tower profile) " " (:method profile) " · " (:actor profile) " · " (:source profile)
              " · " (str/join "、" (:standards profile)))])
   (for [{:keys [id status message objects severity]} checks]
     ^{:key id}
     [:div.er-check [badge status]
      [:div (when (= "blocker" severity) [:b "阻断 · "]) message
       (when (seq objects) [:small (str/join "、" objects)])]
      (if frozen? [:small id] [:button {:on-click #(library/open! id)} id])])])

(defn- stamp [db]
  [(:case db) (:pid db) (get-in db [:drawing_book :active_id]) (get-in db [:remote :drawing-id])])

(defn- analyze [db p] (library/analysis (assoc-in db [:case :engineering_basis :review] p)))
(defn- new-pid-sheet? [db result]
  ;; 新页首存必须与来源图页工艺及待审候选一致。
  (let [saved (get-in db [:remote :drawing-saved])]
    (and (= "pid" (:kind result)) (:pid db) (:drawing_book saved)
         (nil? (sheet-snapshot/saved-content saved (get-in db [:drawing_book :active_id]))))))

(defn- allowed? [db p result]
  (and result (not (new-pid-sheet? db result)) (review/valid-profile? p)
       (not (:basis-base db)) (not (get-in db [:remote :drawing-busy?]))
       (legacy/supportsLegacyModel (clj->js (:case db)))
       (or (not (:tower p)) (some #(= (:tower p) (:id %)) (review/towers (:case db))))
       (or (not (:method p))
           (and (:tower p) (some #(and (= (:method p) (:id %)) (= "candidate" (:status %))) (:choices result))))))

(defn- blocked? [result]
  (some #(and (= "ENG-PC" (:id %)) (= "blocker" (:severity %))) (:checks result)))

(rf/reg-event-db :review/apply
  (fn [db [_ before p preview draw?]]
    (let [result (analyze db p)
          plan (review/preview-drawing (:entries @library/catalog) (:case db) (:pid db) p)]
      (if (and (= before (stamp db)) (= result preview) (allowed? db p result)
               (case draw? :level (get-in result [:professional :level]) :heat (seq (get-in result [:professional :heat :generate])) true (:ready plan) false (not draw?)))
        (let [pid (case draw?
                    :level (pro/append-level (:pid db) (get-in result [:professional :level]) p (str (random-uuid)))
                    :heat (pro/append-heat (:pid db) (get-in result [:professional :heat :generate]) p (str (random-uuid)))
                    true (review/generate (:pid db) plan p (str (random-uuid)) (or (get-in db [:remote :drawing-base]) 1))
                    (:pid db))]
          (-> db
              (assoc-in [:case :engineering_basis :review] p)
              (assoc-in [:case :schema_version] "0.2.0")
              (assoc-in [:case :provenance :review_status] "unreviewed")
              (cond-> pid (assoc :pid (update pid :items
                                             #(mapv (fn [item] (if (contains? #{"confirmed" "rejected"} (:status item))
                                                                  (assoc item :status "needs-review" :reviewer nil) item)) %))))
              (update :pid-ui-revision (fnil inc 0))
              (assoc :review-message (str (case draw? :level "已生成回流罐液位草稿信号。" :heat "已生成再沸供热草稿信号。" true "已生成塔压候选回路。" "已登记本页依据，保留原图元。")
                                          "请核对图面并保存图纸版本。"))
              (as-> next-db (assoc next-db :review-stamp (hash (stamp next-db))))))
        (assoc db :review-stamp (hash (stamp db)) :review-message "图页、知识或资料已改变，请重新检查。")))))

(defn- input [draft k label choices]
  [:label label
   [:select {:aria-label label :value (get @draft k "")
             :on-change #(let [v (.. % -target -value)]
                           (swap! draft (fn [p] (let [p (dissoc p :method)]
                                                  (if (seq v) (assoc p k v) (dissoc p k))))))}
    [:option {:value ""} "未确认"]
    (for [[v title] choices] ^{:key v} [:option {:value v} title])]])

(defn- choice [draft entries {:keys [id tests status title revision]}]
  (let [text (get-in entries [id :active])]
    [:div.er-choice {:class (when (= id (:method @draft)) "selected")}
     [:div [badge status] [:button {:on-click #(library/open! id)} (str id " · " title " · V" revision)]
      (when (= status "candidate")
        [:button {:on-click #(swap! draft assoc :method id)} (if (= id (:method @draft)) "已选" "选用")])]
     [:small (str/join " / " (for [{:keys [requirement match actual]} tests]
                               (str requirement (case match "unknown" "（未知）" "no" (str "（实际 " actual "）") " ✓"))))]
     (when (= status "candidate") [:p (:risk text)])
     (when (= id (:method @draft))
       [:div [:p "PFD · " (:pfd text)] [:p "P&ID · " (:pid text)]
        [:small (:source text) " · " (library/statuses (:status text))]])]))

(defn- editor [db result]
  (r/with-let [draft (r/atom (:profile result)) base (stamp db)]
    (let [p @draft sheets (review/towers (:case db))
          entries (into {} (map (juxt :id identity) (:entries @library/catalog)))
          preview (analyze db p) choices (:choices preview)
          matches (filter #(= "candidate" (:status %)) choices)
          plan (review/preview-drawing (:entries @library/catalog) (:case db) (:pid db) p)
          ok? (and (= base (stamp db)) (allowed? db p preview))
          apply! (fn [draw?] (rf/dispatch [:review/apply base p preview draw?]))]
      [:div.er-editor
       [specialty/conditions draft]
       [:h3 "本页采用的标准"]
       [:p.hint "未勾选时仍做初筛。采用 ISO 10628-1 后，设备标识、进出物料或仪表功能标识缺项按本项目规则阻断送审。其余条款需人工核对。"]
       [:div.er-grid
        (for [id review/standards :let [entry (entries id) active (:active entry)]]
          ^{:key id}
          [:label.er-standard {:title (:title active)}
           [:input {:type "checkbox" :checked (boolean ((set (:standards p)) id))
                    :on-change #(let [checked (.. % -target -checked)]
                                  (swap! draft update :standards (fn [s] (vec (sort ((if checked conj disj) (set s) id))))))}]
           (if-let [[code date] (pro/editions id)]
             [:span code [:small (str " · " date " 实施 · " (:title active))]]
             (first (str/split (:source active) #" · ")))])]
       (when (seq sheets)
         [:div
          [:h3 "塔压方案初筛"]
          [:p.hint "每页登记一座目标塔。净气相采出指全工况对外采出的气体，不含塔内上升蒸气。未知项请留空。"]
          [:div.er-grid
           [input draft :tower "目标精馏塔" (map (fn [t] [(:id t) (str (:tag t) " · " (:id t))]) sheets)]
           (for [[k label values] (take 4 review/fields)] ^{:key k} [input draft k label values])
           (for [[k label values] (take 2 (drop 5 review/fields))] ^{:key k} [input draft k label values])
           (when (= "water" (:cooling p)) (into [input draft] (nth review/fields 4)))]
          [:details [:summary "更多工况 · 标高、均压、过冷与辅助控制"]
           [:div.er-grid (for [[k label values] (drop 7 review/fields)] ^{:key k} [input draft k label values])]]
          (when-let [reason (review/inconsistency p)] [:p.inline-error reason])
          [:h4 (str (count matches) " / 19 种条件匹配 · 仅作候选")]
          (for [item matches] ^{:key (:id item)} [choice draft entries item])
          [:details [:summary "查看待补条件、排除原因与人工核查项"]
           (for [item choices :when (not= "candidate" (:status item))]
             ^{:key (:id item)} [choice draft entries item])]
          (when (:method p)
            [:button {:on-click #(swap! draft dissoc :method)} (str "取消选用 " (:method p))])])
       [:h3 "专项审查与资料登记"]
       [specialty/metrics preview]
       [:details.sp-current
        [:summary "典型设计对照与条款适用性"]
        [:p.hint "对照实际信号和操纵量。变更液位配对须单独复核现有控制权，系统不会替换已有回路。"]
        (for [{:keys [id message status]} (:checks preview)
              :when (or (str/starts-with? id "TD-") (str/starts-with? id "AQ-") (= id "STD-19"))]
          ^{:key id} [:div.er-check [badge status] [:div message] [:button {:on-click #(library/open! id)} id]])]
       [specialty/ledger preview draft]
       [:div.er-grid
        (for [[k title n] [[:actor "登记人" 80] [:source "资料编号、版本与工况依据" 300]]]
          ^{:key k} [:label title [:input {:value (get p k "") :max-length n :aria-label title
                                        :on-change #(swap! draft assoc k (.. % -target -value))}]])]
       [:div.er-preview
        [:strong "应用预览 · " (or (:method p) "仅登记条件")]
        [:p (cond (and (:withdraw plan) (:ready plan)) (str "仅登记会保留冲突。改用新回路将撤回原 PIC → 冷却水信号，保留阀门、仪表及撤回记录。新路径 "
                                             (:from plan) " / PIC → " (:to plan) " / 调节阀。")
                  (blocked? preview) "存在冲突，保留原图并阻断送审。"
                  (:manual plan) (:manual plan)
                  :else (str (if (:existing plan) "已有信号，复用现有路径 " "候选路径 ")
                             (:from plan) " / PIC → " (:to plan) " / 调节阀。"))]
        (when (:ready plan)
          [:small (str "将" (if (:source plan) "复用塔顶 PIC" "新增塔顶 PIC") "、" (if (:valve plan) "复用冷却水调节阀" "新增调节阀") "并新增一条草稿信号。")])
        (when-let [level (get-in preview [:professional :level])]
          [:p (str "可补充液位草稿信号 · " (:rule level) " · " (:source_id level) " → " (:target_id level))])
        (when-let [pairs (seq (get-in preview [:professional :heat :generate]))]
          [:p (str "可补充供热草稿信号 · " (str/join "、" (map #(str/join " → " %) pairs)))])
        (when (not= p (:profile result))
          [:details [:summary "预览变更后的检查"] [results preview false]])
        [:p.hint "需填写登记人与资料依据，选用方法须明确目标塔。应用将把已确认和已拒绝的对象转回待复审，原决定保留在历史版本中。"]
        (when (:basis-base db) [:p.inline-error "请先处理工程依据说明草稿。"])
        [:div.form-actions
         [:button {:disabled (or (not ok?) (= p (:profile result))) :on-click #(apply! false)} "登记到本页"]
         (when (:ready plan)
           [:button.primary {:disabled (not ok?) :on-click #(apply! true)} (if (:withdraw plan) "撤回原信号并生成新回路" "登记并生成候选回路")])
         (when (seq (get-in preview [:professional :heat :generate]))
           [:button.primary {:disabled (not ok?) :on-click #(apply! :heat)} "登记并补充供热信号"])
         (when (get-in preview [:professional :level])
           [:button.primary {:disabled (not ok?) :on-click #(apply! :level)} "登记并补充液位信号"])
         [:button {:on-click #(reset! draft (:profile result))} "重置预览"]]]])))

(defn panel [db]
  (when-let [result (library/analysis db)]
    [:div.er-panel
     [:details.sp-current
      [:summary (str "当前图页 · " (count (:checks result)) " 项检查 · "
                     (count (filter #(= "blocker" (:severity %)) (:checks result))) " 项初筛阻断")]
      [results result false]]
     (when (= (hash (stamp db)) (:review-stamp db)) [:p.basis-notice {:role "status"} (:review-message db)])
     (cond
       (not (legacy/supportsLegacyModel (clj->js (:case db)))) [:p.hint "含支路的图页只做检查。"]
       (new-pid-sheet? db result)
       [:p.basis-notice "新建 P&ID 图页须先保存原始候选。请点击「保存图纸版本」，保存后即可登记本页资料和调整方案。"]
       :else ^{:key (str (get-in db [:drawing_book :active_id]) "-" (hash (stamp db)))} [editor db result])]))
