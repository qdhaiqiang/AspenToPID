(ns aspen-to-pid.frontend.design-review
  (:require [reagent.core :as r]
            [clojure.string :as str]))

(def stages {"draft" "未送校" "submit" "待校核" "check" "待审核" "approve" "审核记录已锁定"
             "return" "已退回" "stale" "依据已变化，须重新核对"})
(def actions {"inspect" "逐图验收" "submit" "送校" "check" "校核通过" "approve" "审核并锁定记录" "return" "退回"})
(def tables {"equipment" "设备" "lines" "管线" "instruments" "仪表阀门" "signals" "信号" "causes" "因果表"})

(defn- download! [data name]
  (let [a (.createElement js/document "a")
        url (.createObjectURL js/URL (js/Blob. #js [(js/JSON.stringify data nil 2)] #js {:type "application/json"}))]
    (set! (.-href a) url)
    (set! (.-download a) name)
    (.click a)
    (js/setTimeout #(.revokeObjectURL js/URL url) 1000)))

(defn- request! [state url body]
  (let [comparison? (= "compare" (:action body))]
    (swap! state assoc :busy true :error nil)
    (-> (js/fetch url (if body #js {:method "POST" :headers #js {"Content-Type" "application/json"}
                                    :body (js/JSON.stringify (clj->js body))}
                          #js {:cache "no-store"}))
        (.then (fn [response]
                 (-> (.json response)
                     (.then (fn [raw]
                              (let [result (js->clj raw :keywordize-keys true)]
                                (cond
                                  (not (.-ok response)) (swap! state assoc :error (get-in result [:error :message]) :busy false)
                                  comparison? (swap! state assoc :comparison result :busy false)
                                  :else (reset! state {:data result :raw raw}))))))))
        (.catch #(swap! state assoc :busy false :error "读取校审结果失败，请刷新后核实记录。")))))

(defn- excel! [state url file]
  (swap! state assoc :busy true)
  (-> (js/fetch (str url ".xlsx")
                #js {:method "POST" :body file :headers #js {"Content-Type" "application/octet-stream"}})
      (.then (fn [response]
               (-> (.json response)
                   (.then (fn [raw]
                            (if (.-ok response)
                              (swap! state assoc :busy false :file (aget raw "register")
                                     :comparison (dissoc (js->clj raw :keywordize-keys true) :register))
                              (swap! state assoc :busy false :error (aget raw "error" "message"))))))))
      (.catch #(swap! state assoc :busy false :error "Excel 比对失败，请检查清单版本和文件格式。"))))

(defn- compare-file! [state url input]
  (let [file (aget (.-files input) 0)]
    (set! (.-value input) "")
    (when file
      (swap! state dissoc :file :comparison :error)
      (cond
        (> (.-size file) 4100000) (swap! state assoc :error "清单过大，请按图册拆分。")
        (str/ends-with? (str/lower-case (.-name file)) ".xlsx") (excel! state url file)
        :else (do (swap! state assoc :busy true)
            (-> (.text file)
                (.then (fn [s]
                         (let [file-data (js/JSON.parse s)]
                           (swap! state assoc :file file-data)
                           (request! state url {:action "compare" :register file-data}))))
                (.catch #(swap! state assoc :busy false :error "无法读取 JSON 清单。"))))))))

(defn- coverage [matrix]
  (let [active (remove #(= "未采用" (:state %)) matrix)
        focus (remove #(#{"本页未触发" "仅索引"} (:state %)) active)
        gaps (filter #(#{"阻断" "依据已退回" "资料待核"} (:state %)) focus)]
    [:details.p4-matrix
     [:summary "规范覆盖矩阵 · 已采用范围 " (count active) " / " (count matrix) " 项 · 待处理 " (count gaps)]
     [:p.hint "按库内索引和条款分别计数。初筛和资料登记不代表标准全文符合性。"]
     [:div.p4-scroll
      [:table
       [:thead [:tr [:th "依据"] [:th "检查内容"] [:th "结果"]]]
       [:tbody
        (for [{:keys [id title revision url state source note objects]} (sort-by #(= "未采用" (:state %)) matrix)]
          ^{:key id}
          [:tr {:class (cond (= state "未采用") "unused" (#{"阻断" "依据已退回" "资料待核"} state) "gap")}
           [:td (if url [:a {:href url :target "_blank" :rel "noopener noreferrer"} source] source)
            [:small id " · V" revision]]
           [:td title (when note [:small note]) (when (seq objects) [:small (str/join "、" (take 5 objects))])]
           [:td state]])]]]]))

(defn- inspection [state page disabled? act!]
  (let [sheet (:sheet_id page) path [:forms sheet]
        form (get-in @state path) refs (get-in page [:sheet_review :references])
        src (some #(when (= (:id %) (:reference form)) %) refs)
        previous (get-in @state [:data :reviewed (keyword sheet)])
        update! (fn [k v] (swap! state assoc-in (conj path k) v))]
    [:details.p4-inspect
     [:summary (:title page) " · " (str/upper-case (:kind page)) " · "
      (case (:result previous) "accepted" "已登记通过" "revise" "需修改" "待验收")]
     [coverage (get-in page [:sheet_review :matrix])]
     (when previous [:p "上次记录 · " (:actor previous) " · " (:reference previous) " · " (:note previous)])
     [:label "案例与典型图对照"
      [:select {:value (or (:reference form) "") :on-change #(swap! state assoc-in path {:reference (.. % -target -value)})}
       [:option {:value ""} "选择本页参考依据"]
       (for [ref refs] ^{:key (:id ref)} [:option {:value (:id ref)} (:title ref)])
       [:option {:value "project"} "项目自有依据 · 在意见中填写编号及版次"]]]
     (when src
       [:div.p4-source
        [:a {:href (:url src) :target "_blank" :rel "noopener noreferrer"} (:source src) " ↗"]
        [:p (str/join " → " (:route src))]
        [:p [:b "本页结构　"] (:comparison src)]
        [:p [:b "人工核实　"] (:note src)]
        [:small "V" (:revision src) " · " (if (= "approved" (:status src)) "知识修订已通过" "参考资料待核对") " · 不自动补线"]])
     (when (and (not disabled?) (seq (:reference form)))
       [:div
        (for [[k label] [[:ports "图例、端口与物流去向"] [:controls "控制、保护及条款适用性"] [:print "实际分幅成品与图签"]]]
          ^{:key k} [:label.p4-check [:input {:type "checkbox" :checked (boolean (get form k))
                                            :on-change #(update! k (.. % -target -checked))}] label])
        (for [[k label n] [[:actor "验收人" 80] [:note "验收意见与原件定位" 500]]]
          ^{:key k} [:label label [:input {:value (or (get form k) "") :max-length n
                                         :on-change #(update! k (.. % -target -value))}]])
        [:div.form-actions
         (for [[v label] [["revise" "记录需修改"] ["accepted" "登记本页通过"]]]
           ^{:key v} [:button {:on-click #(act! (assoc form :sheet sheet :result v))} label])]])]))

(defn panel [id v current?]
  (r/with-let [state (r/atom {})]
    (let [{:keys [raw data file busy error comparison]} @state
          url (str "/api/drawings/" id "/versions/" v "/design-review")
          stage (:state data)
          submit? (contains? #{"draft" "return"} stage)
          blocked? (or busy (not current?) (not= v (:head_version data)))
          act! (fn [action]
                 (request! state url (cond-> (merge (select-keys @state [:actor :note :document])
                                                    {:binding (:binding data) :expected (count (:events data)) :action action})
                                       (= action "submit") (assoc :register file)
                                       (and (= action "approve") (:archive @state)) (assoc :atlas (:atlas @state)))))]
      [:details.sp-current.design-review
       [:summary (str "跨表核对与图纸校审 · V" v " " (stages stage))]
       [:p.hint "读取保存版生成五类清单。请按相同结构整理外部文件，保留图号、版本、图页与对象 ID。上传只比较，不改图。"]
       [:button {:disabled busy :on-click #(request! state url nil)} "读取校审与图签"]
       (when error [:p.inline-error error])
       (when data
         [:div
          [:h4 "逐图验收 · " (if (:complete data) "已完成" "待逐页核实")]
          (when-not (:current data) [:p.inline-error "保存版条款或参考资料已变化，请另存版本并重新核对。"])
          (for [page (:pages data)]
            ^{:key (:sheet_id page)}
            [inspection state page (or blocked? (not submit?) (not (:current data)))
             #(request! state url (merge % {:action "inspect" :expected (count (:events data)) :binding (:binding data)}))])
          [:p (str/join "　" (for [[k n] (get-in data [:inspection :counts])] (str (tables (name k)) " " n)))]
          (for [[i issue] (map-indexed vector (get-in data [:inspection :issues]))]
            ^{:key i} [:p.inline-error (:message issue)])
          [:div.form-actions
           [:button {:on-click #(download! (.-register raw) (str "register-" id "-v" v ".json"))} "下载清单模板"]
           [:a.upload-button {:href (str url ".xlsx") :download true} "下载 Excel 五表"]
           [:label.upload-button "比对外部清单" [:input {:type "file" :disabled busy :accept ".json,.xlsx" :aria-label "比对外部清单"
                                                   :on-change #(compare-file! state url (.-target %))}]]
           [:button {:on-click #(download! raw (str "review-" id "-v" v ".json"))} "下载校审记录"]]
          (when comparison
            [:div [:strong (str "清单差异 " (:count comparison) " 行" (when (> (:count comparison) 100) "，显示前 100 行"))]
             (for [[i row] (map-indexed vector (:differences comparison))]
               ^{:key i} [:article [:b (str (:sheet row) " · " (tables (:table row)) " · " (:id row) " · " (:reason row))]
                          (for [change (:changes row)]
                            ^{:key (:field change)} [:p (:field change) "　模型 " (pr-str (:model change)) "　外表 " (pr-str (:external change))])])])
          [:p.hint "姓名为自填，三人分工按姓名检查。审核只锁定当前版本的记录，不能代替签章。请另查原件和实际打印成品。"]
          (for [event (:events data)]
            ^{:key (:seq event)} [:p (:created_at event) " · " (actions (:action event)) (when (:sheet event) (str " " (:sheet event) " · " (:reference event) " · " (if (= "accepted" (:result event)) "已通过" "需修改"))) " · " (:actor event) " · " (:note event)
                                  (when (:document event) (str " · " (:document event)))])
          (when (not= stage "approve")
            [:div
             (when-not (:ready data) [:p.inline-error "送校前请完成逐图验收与图签、消除图表差异并核对保存时和当前数据门禁。"])
             (when (= "check" stage)
               [:div
                [:label.p4-check [:input {:type "checkbox" :checked (boolean (:archive @state))
                                          :on-change #(swap! state assoc :archive (.. % -target -checked))}]
                 "审核通过时收录至工作区企业典型图库（请先确认复用权）"]
                (when (:archive @state)
                  [:label "适用范围与复用限制" [:input {:max-length 180 :value (or (:atlas @state) "")
                                                      :on-change #(swap! state assoc :atlas (.. % -target -value))}]])])
             [:div.er-grid
              (for [[k label n] [[:actor "经办人" 80] [:note "校审意见" 500] [:document "外表编号与版次" 180]]
                    :when (or submit? (not= k :document))]
                ^{:key k} [:label label [:input {:value (get @state k "") :disabled busy :max-length n
                                         :on-change #(swap! state assoc k (.. % -target -value))}]])]
             [:div.form-actions
              (for [action (case stage "submit" ["check" "return"] "check" ["approve" "return"] "stale" ["return"] ["submit"])]
                ^{:key action}
                [:button {:on-click #(act! action)
                          :disabled (or blocked? (and (not= "return" action) (not (:ready data)))
                                        (and (= action "submit") (not= 0 (:count comparison))))} (actions action)])]])])])))
