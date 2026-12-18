(ns aspen-to-pid.frontend.engineering-library
  (:require [aspen-to-pid.knowledge-trace :as trace]
            [aspen-to-pid.distillation-review :as review]
            [aspen-to-pid.frontend.sheet-book :as book]
            [clojure.string :as str]
            [re-frame.core :as rf]
            [reagent.core :as r]))

(def fields [[:title "标题"] [:scope "适用条件"] [:pfd "PFD 核对项"] [:pid "P&ID 核对项"]
             [:risk "限制与风险"] [:source "依据与出处"]])
(def statuses {"pending" "待审核" "approved" "已通过" "rejected" "已退回"})
(defonce catalog (r/atom nil))
(defonce error (r/atom nil))
(defonce selection (r/atom {}))
(defonce operation (r/atom nil))
(defonce history (r/atom nil))
(defonce busy (r/atom false))
(defonce notice (r/atom nil))

(defn- request! [id body success]
  (reset! error nil)
  (-> (js/fetch (str "/api/knowledge" (when id (str "/" id)))
                (if body #js {:method "POST" :headers #js {"Content-Type" "application/json"}
                              :body (js/JSON.stringify (clj->js body))} #js {}))
      (.then (fn [response]
               (-> (.json response)
                   (.then (fn [raw]
                            (let [data (js->clj raw :keywordize-keys true)]
                              (if (.-ok response) (success data)
                                  (reset! error (get-in data [:error :message] "知识库请求失败")))))))))
      (.catch (fn [_] (reset! error "无法读取工程知识库，请检查本地服务并刷新。")))))

(defonce serial (atom 0))
(defn load! []
  (let [n (swap! serial inc)]
    (request! nil nil #(when (= n @serial) (reset! catalog %)))))

(defn analysis [db]
  (when @catalog
    (review/evaluate (:entries @catalog) (:case db) (:pid db) (or (:kind (book/current-sheet db)) "pfd"))))

(defn usage [db]
  (when-let [result (analysis db)]
    (let [entries (:entries @catalog)]
      (review/merge-refs entries result (trace/references entries (:case db) (:pid db))))))

(defn- choose! [params]
  (reset! selection params)
  (reset! history nil)
  (reset! notice nil))

(defn open! [id]
  (choose! {:id (or (:id @operation) id)})
  (rf/dispatch [:knowledge/open]))

(defn- badge [v]
  [:span.kb-badge {:class (:status v)} (str "V" (:revision v) " · " (statuses (:status v)))])

(defn- values [v]
  [:dl.kb-values
   (for [[k label] (rest fields)]
     ^{:key k} [:div [:dt label] [:dd (get v k)]])])

(defn citations [rows frozen?]
  [:div.kb-citations
   (when-not frozen?
     [:p.hint "按当前对象匹配。端口检查只比较已填字段，模板匹配不能证明方案适用。保存版本时服务端重新匹配并冻结。"])
   (if (seq rows)
     (for [v rows]
       ^{:key (:id v)}
       [:details
        [:summary [:strong (:title v)] " · " (:usage v) " " [badge v]
         [:div.kb-objects (str/join "、" (:objects v))]]
        [:small (:id v) " · " (:actor v) " · " (:reason v)]
        [values v]
        (when (and (:builtin_source v) (not= (:source v) (:builtin_source v)))
          [:p.kb-note "原始依据 · " (:builtin_source v)])
        [:button {:on-click #(open! (:id v))} "查看当前知识条目"]])
     [:p.hint (if (nil? rows) "没有可读取的知识快照。" "未匹配到已登记的对象依据，仍需人工核对。")])])

(defn- start! [entry action version]
  (reset! notice nil)
  (reset! operation {:id (:id entry) :expected (get-in entry [:latest :revision])
                     :action action :actor "" :reason ""
                     :fields (select-keys version (map first fields))}))

(defn- submit! []
  (let [{:keys [id action] :as op} @operation]
    (reset! busy true)
    (-> (request! id (cond-> (dissoc op :id) (not= action "edit") (dissoc :fields))
                  (fn [v]
                    (reset! operation nil)
                    (choose! {:id id})
                    (reset! notice (str "已保存 V" (:revision v) " · " (statuses (:status v))))
                    (load!)))
        (.finally #(reset! busy false)))))

(defn- edit-form [{:keys [action actor reason expected] draft :fields}]
  (let [edit? (= "edit" action)
        set-value (fn [path e] (swap! operation assoc-in path (.. e -target -value)))]
    [:form.kb-editor {:on-submit (fn [event] (.preventDefault event) (submit!))}
     [:h3 (str (if edit? "修订说明" "审核知识") " · 基于 V" expected)]
     (when edit?
       (for [[k label] fields]
         ^{:key k} [:label label
                    [:textarea {:rows (if (= k :title) 1 2) :required true :max-length (if (= k :title) 120 1500)
                                :value (get draft k) :on-change #(set-value [:fields k] %)}]]))
     [:label (if edit? "修订人" "审核人")
      [:input {:required true :max-length 80 :value actor :on-change #(set-value [:actor] %)}]]
     [:label (if edit? "修订理由" "审核意见")
      [:textarea {:required true :max-length 500 :rows 2 :value reason :on-change #(set-value [:reason] %)}]]
     [:p "姓名为本地登记，未经身份认证。通过后更新新保存图页的引用说明，已有图纸、程序检查和接管均保持原样。"]
     (when @error [:p.inline-error {:role "alert"} @error])
     [:div.kb-actions
      [:button.primary {:type "submit" :disabled @busy}
       ({"edit" "保存待审版本" "approve" "确认通过" "reject" "确认退回"} action)]
      [:button {:type "button" :disabled @busy :on-click #(reset! operation nil)} "取消"]]]))

(defn- version-info [v]
  [:div.kb-version [badge v] [:span (:actor v) " · " (:reason v)]
   (when (:at v) [:time (.toLocaleString (js/Date. (:at v)))])])

(defn- detail [{:keys [id latest active original category type url references] :as entry}]
  (let [op (when (= id (:id @operation)) @operation)]
    [:article.kb-detail
     [:div.kb-code (str category " / " id (when type (str " · " type)))]
     [:h2 (:title latest)]
     [version-info latest]
     (when (seq (:route entry))
       [:div.p4-source
        [:b "功能关系导读 · 原图见下方出处"]
        [:div.p4-route
         (for [[i label] (map-indexed vector (:route entry))]
           ^{:key i} [:span label])]
        [:small "示意仅供流程对照，不能作为接管、设备内件或现场施工依据。"]])
     (when (not= latest active)
       [:details.kb-current
        [:summary "当前出图引用 V" (:revision active) " · " (statuses (:status active)) " · 展开对照"]
        [:strong (:title active)] [values active]])
     (when-not (= "edit" (:action op)) [values latest])
     (when (and url (not op))
       [:a {:href url :target "_blank" :rel "noopener noreferrer"} "查看内置参考来源 ↗"])
     (for [{:keys [url title]} references]
       ^{:key url} [:p [:a {:href url :target "_blank" :rel "noopener noreferrer"} title " ↗"]])
     (when (and (= category "塔压控制") (not op))
       [:p.kb-note "分类按净气相采出与调节方式划分。1 为始终有气相采出，2 为可降至零，3 为稳态净采出为零。A 调节气量，B/C 调节工艺侧面积或热通量，D/E 调节公用工程侧面积或热通量。"])
     (when (= "塔压控制" category)
       (let [row (first (filter #(= id (:id %)) (review/options (:entries @catalog) {})))]
         [:p.kb-note "程序筛选条件 · " (str/join " / " (map :requirement (:tests row)))
          (when (= "DIST-PC-005" id) " · 仅人工复核") "。修订文字不改写筛选程序。"]))
     (when (or (:signal entry) (:rule entry) (:trip entry) (:flag entry) (#{"clause" "pattern"} (:type entry)))
       [:p.kb-note "固定程序依据 · " (:scope original) " · " (if (or (:rule entry) (:flag entry)) (:pfd original) (:pid original))
        "。修订文字不会改写程序逻辑。"])
     (if op [edit-form op]
         [:div.kb-actions
          [:button.primary {:on-click #(start! entry "edit" latest)} "修改知识"]
          (when (= "pending" (:status latest))
            [:<> [:button {:on-click #(start! entry "approve" latest)} "审核通过"]
             [:button {:on-click #(start! entry "reject" latest)} "退回修订"]])
          [:button {:on-click #(if (= id (:id @history)) (reset! history nil)
                                 (request! id nil (fn [vs] (reset! history {:id id :versions vs}))))}
           (if (= id (:id @history)) "收起历史" "版本历史")]])
     (when (and (not op) (= id (:id @history)))
       (for [v (:versions @history)]
         ^{:key (:revision v)}
         [:details.kb-history [:summary (str "V" (:revision v) " · " (:title v) " · " (statuses (:status v)))]
          [version-info v] [values v]
          (when (< (:revision v) (:revision latest))
            [:button {:on-click #(start! entry "edit" v)} "以此版本重新修订"])]))]))

(defn panel []
  (let [{:keys [category query status id]} @selection
        entries (:entries @catalog)
        matched (filter (fn [item]
                          (and (or (not category) (= category (:category item)))
                               (or (str/blank? status) (= status (get-in item [:latest :status])))
                               (str/includes? (str/lower-case (str (:id item) " " (:type item) " " (:category item) " "
                                                                   (str/join " " (vals (:latest item)))))
                                              (str/lower-case (str/trim (or query "")))))) entries)
        selected (or (some #(when (= (:id %) id) %) matched) (first matched))
        change (fn [key value] (choose! (assoc @selection key value :id nil)))
        editing? (some? @operation)]
    [:main.kb-page
     [:div.kb-inner
      [:header.kb-heading
       [:div [:h1 "工程知识库"] [:p "连续精馏 · 共 " (count entries) " 条 · 内置包 " (:version @catalog)]]
       [:button {:disabled editing? :on-click load!} "刷新知识库"]]
      [:p.kb-notice "全工作区共享。内置资料待核对，标准索引仅供查阅。知识审核不代替项目选型、条款核验或工程审签。"]
      (when (and @error (not editing?)) [:p.inline-error {:role "alert"} @error])
      (when @notice [:p.kb-notice {:role "status"} @notice])
      [:details.p4-archive
       [:summary "企业典型图库 · " (count (:atlas @catalog)) " 套已收录图册"]
       [:p "仅列出在审核并锁定时主动收录的版本。复用副本保留工艺数据和项目资料，清空图号、人员、日期与版次。导入后须按新工况重新核实。"]
       (if (seq (:atlas @catalog))
         (for [{:keys [drawing_id version titles actor atlas created_at]} (:atlas @catalog)]
           ^{:key (str drawing_id "/" version)}
           [:article
            [:b (str/join " · " titles) "　V" version]
            [:p atlas] [:small "本地审核登记 " actor " · " created_at " · " drawing_id]
            [:a {:href (str "/api/drawings/" drawing_id "/versions/" version "/template-book") :download true}
             "下载图册副本"]])
         [:p.hint "暂无企业图册。可在下方「典型设计图集」查公开来源，或在校审时登记企业图册的适用范围。"])]
      [:div.kb-tabs
       (for [c (cons nil (distinct (map :category entries)))]
         ^{:key (or c "all")}
         [:button {:class (when (= category c) "selected") :disabled editing? :on-click #(change :category c)}
          (or c "全部") " " (if c (count (filter #(= c (:category %)) entries)) (count entries))])]
      [:div.kb-grid
       [:aside.kb-index
        [:div.kb-filters
         [:input {:placeholder "搜索标题、编号或内容" :aria-label "搜索知识" :disabled editing?
                  :value (or query "") :on-change #(change :query (.. % -target -value))}]
         [:select {:aria-label "审核状态" :value (or status "") :disabled editing?
                   :on-change #(change :status (.. % -target -value))}
          [:option {:value ""} "全部状态"]
          (for [[key label] statuses] ^{:key key} [:option {:value key} label])]]
        [:div.kb-list
         (for [entry matched]
           ^{:key (:id entry)}
           [:button.kb-row {:aria-current (= (:id entry) (:id selected)) :disabled editing?
                            :on-click #(choose! (assoc @selection :id (:id entry)))}
            [:span (get-in entry [:latest :title])]
            [:small (str (:id entry) " " (:type entry)) [badge (:latest entry)]]])]]
       (if selected ^{:key (:id selected)} [detail selected]
           [:p.kb-empty (if @catalog "没有匹配条目，请调整搜索条件。" "正在读取工程知识库…")])]]]))
