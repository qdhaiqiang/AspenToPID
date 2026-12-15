(ns aspen-to-pid.frontend.storage
  "提供图纸与图例服务端版本管理界面。"
  (:require [aspen-to-pid.frontend.remote :as remote] [aspen-to-pid.frontend.draft-recovery :as recovery]
            [aspen-to-pid.frontend.pid-drag :as drag]
            [re-frame.core :as rf]
            ["./version-diff.js" :as version-diff]))

(rf/reg-event-fx :storage/compare
  (fn [{:keys [db]} [_ version]]
    (let [id (get-in db [:remote :drawing-id]) base (get-in db [:remote :drawing-base])]
      {:db (assoc db :version-comparison {:loading? true :target [id base version]})
       :http {:url (str "/api/assets/drawing/" id "/versions/" version "?branch_model=1")
              :success [:storage/compare-loaded id base version] :failure [:storage/compare-failed id base version]}})))

(rf/reg-event-db :storage/compare-loaded
  (fn [db [_ id base version result]]
    (if (and (= [id base version] (get-in db [:version-comparison :target]))
             (= id (get-in db [:remote :drawing-id])) (= base (get-in db [:remote :drawing-base])))
      (assoc db :version-comparison {:target [id base version]
        :items (js->clj (version-diff/compareSnapshots (clj->js (:snapshot result))
                        (clj->js (get-in db [:remote :drawing-saved]))) :keywordize-keys true)}) db)))

(rf/reg-event-db :storage/compare-failed
  (fn [db [_ id base version error]]
    (if (= [id base version] (get-in db [:version-comparison :target]))
      (assoc db :version-comparison {:target [id base version] :error (get-in error [:error :message] "版本比较失败")}) db)))

(rf/reg-event-fx :storage/reimport-evidence
  (fn [{:keys [db]} [_ version offset]]
    (let [id (get-in db [:remote :drawing-id]) token (str (random-uuid))]
      (when id
        {:db (assoc db :reimport-evidence {:target [id version offset] :token token :loading? true})
         :http {:url (str "/api/drawings/" (js/encodeURIComponent id) "/versions/" version "/reimport-evidence/" offset)
                :success [:storage/reimport-evidence-loaded id version offset token]
                :failure [:storage/reimport-evidence-failed id version offset token]}}))))

(rf/reg-event-db :storage/reimport-evidence-loaded
  (fn [db [_ id version offset token result]]
    (if (and (= [id version offset] (get-in db [:reimport-evidence :target]))
             (= token (get-in db [:reimport-evidence :token]))
             (= id (get-in db [:remote :drawing-id])))
      (assoc db :reimport-evidence {:target [id version offset] :data result}) db)))

(rf/reg-event-db :storage/reimport-evidence-failed
  (fn [db [_ id version offset token error]]
    (if (and (= [id version offset] (get-in db [:reimport-evidence :target]))
             (= token (get-in db [:reimport-evidence :token]))
             (= id (get-in db [:remote :drawing-id])))
      (assoc db :reimport-evidence {:target [id version offset] :error (get-in error [:error :message] "重导入证据加载失败")}) db)))

(rf/reg-event-db :storage/close-reimport-evidence
  (fn [db _] (dissoc db :reimport-evidence)))

(rf/reg-event-fx :storage/reimport-exclusions
  (fn [{:keys [db]} [_ version offset]]
    (let [id (get-in db [:remote :drawing-id]) token (str (random-uuid))]
      (when id
        {:db (assoc db :reimport-exclusions {:target [id version offset] :token token :loading? true})
         :http {:url (str "/api/drawings/" (js/encodeURIComponent id) "/versions/" version "/reimport-exclusions/" offset)
                :success [:storage/reimport-exclusions-loaded id version offset token]
                :failure [:storage/reimport-exclusions-failed id version offset token]}}))))

(rf/reg-event-db :storage/reimport-exclusions-loaded
  (fn [db [_ id version offset token result]]
    (if (and (= [id version offset] (get-in db [:reimport-exclusions :target]))
             (= token (get-in db [:reimport-exclusions :token]))
             (= id (get-in db [:remote :drawing-id])))
      (assoc db :reimport-exclusions {:target [id version offset] :data result}) db)))

(rf/reg-event-db :storage/reimport-exclusions-failed
  (fn [db [_ id version offset token error]]
    (if (and (= [id version offset] (get-in db [:reimport-exclusions :target]))
             (= token (get-in db [:reimport-exclusions :token]))
             (= id (get-in db [:remote :drawing-id])))
      (assoc db :reimport-exclusions {:target [id version offset] :error (get-in error [:error :message] "模型与源的差异加载失败")}) db)))

(defn- drawing-dirty?
  "判断当前画布与已加载版本是否不同。"
  [db]
  (and (:case db) (not (remote/saved-view? (remote/drawing-snapshot db) (get-in db [:remote :drawing-saved])))))

(defn- request-action!
  "在可能丢弃未保存修改时显示页面内确认操作。"
  [needs-confirm? message action]
  (if needs-confirm?
    (rf/dispatch [:remote/request-confirm message action])
    (rf/dispatch action)))

(defn- drawing-action!
  "请求不会静默覆盖当前画布的操作。"
  [db action]
  (request-action! (drawing-dirty? db) "当前画布有未保存的修改，继续会替换这些修改。" action))

(defn- library-action!
  "请求不会静默覆盖当前图例草稿的操作。"
  [db action]
  (request-action! (not= (remote/library-snapshot db) (get-in db [:remote :library-saved]))
                   "当前图例与服务器版本不同，继续会替换当前图例草稿。" action))

(defn- drawing-row
  "显示一张服务端图纸及其打开操作。"
  [db item]
  [:div.version-row
   [:span [:strong (:name item)] [:small (str "  当前 V" (:head_version item))]]
   [:button {:disabled (get-in db [:remote :drawing-busy?])
             :on-click #(drawing-action! db [:remote/open-drawing (:id item) nil])} "打开"]])

(defn- drawing-history-row
  "查看或将图纸历史版本恢复为新版本。"
  [db item]
  [:div.version-row
   [:span (str "V" (:version item) " · " (:created_at item)
               (when (:restored_from item) (str " · 恢复自 V" (:restored_from item))))]
   [:div.row-actions
    [:button {:disabled (get-in db [:remote :drawing-busy?])
              :on-click #(drawing-action! db [:remote/open-drawing (get-in db [:remote :drawing-id]) (:version item)])} "查看"]
    [:button {:disabled (get-in db [:remote :drawing-busy?])
              :on-click #(rf/dispatch [:storage/compare (:version item)])} "与当前版本比较"]
    (when (= 1 (:has_dxf_review item))
      [:button {:on-click #(rf/dispatch [:remote/load-dxf-review (get-in db [:remote :drawing-id]) (:version item)])} "查看审核"])
    (when (= 1 (:has_reimport_evidence item))
      [:button {:on-click #(rf/dispatch [:storage/reimport-evidence (:version item) 0])} "查看重导入证据"])
    [:button {:disabled (get-in db [:remote :drawing-busy?])
              :on-click #(drawing-action! db [:remote/restore-drawing (:version item)])} "恢复为新版本"]]])

(defn- drawing-panel
  "展示图纸保存、列表和历史版本。"
  [db]
  (let [{:keys [drawing-id drawing-name drawing-base drawing-head drawing-busy? drawings drawing-versions drawing-message]} (:remote db)]
    [:div.storage-column
     [:h3 "图纸版本"]
     [:label.form-field [:span "图纸名称"]
      [:input {:value (or drawing-name "未命名流程图") :disabled (boolean (or drawing-id drawing-busy?)) :max-length 100
               :on-change #(rf/dispatch-sync [:remote/name (.. % -target -value)])}]]
     [:label.form-field [:span "修改人（可选，未经身份认证）"]
      [:input {:value (get-in db [:remote :editor] "") :max-length 100 :on-change #(rf/dispatch-sync [:remote/editor (.. % -target -value)])}]]
     [:label.form-field [:span "本次保存说明 / 修改依据（可选）"]
      [:input {:value (get-in db [:remote :reason] "") :max-length 200 :on-change #(rf/dispatch-sync [:remote/reason (.. % -target -value)])}]]
     [:div.form-actions
      [:button.primary {:disabled (or drawing-busy? (nil? (:case db)) (not (drag/editable-version? db)))
                        :on-click #(rf/dispatch [:remote/save-drawing])} "保存图纸版本"]
      [:button {:disabled drawing-busy? :on-click #(rf/dispatch [:remote/new-drawing])} "基于当前画布新建"]]
     [:p.hint (str (or drawing-message "尚未保存图纸")
                   (when drawing-id (str " · 当前 V" drawing-base " / 最新 V" drawing-head))
                   (when (drawing-dirty? db) " · 当前有未保存修改"))]
     (when (get-in db [:remote :drawing-conflict?])
       [:div.table-notice {:role "alert"}
        [:strong "保存冲突：当前草稿未被覆盖。"]
        [:p "可先点“基于当前画布新建”并另存草稿，再查看最新版本及比较历史；打开其他版本会要求确认。系统不自动合并工程连接。"]])
     [:h4 "浏览器本地恢复草稿"]
     [:p.hint "未保存图纸及可能的原文件会暂存在此浏览器；本地保存完成后可恢复，服务器保存成功后会尝试清理本地副本。"]
     [:button {:on-click #(rf/dispatch [:recovery/scan])} "刷新本地草稿列表"]
     (when-let [error (:recovery-error db)] [:p.inline-error {:role "alert"} error])
     (let [rows (remove #(= (.-id %) (or (get-in db [:pending-input :id]) (get-in db [:recovery-source :id]))) (filter #(recovery/belongs? db %) (:recovery-rows db)))]
       (if (seq rows)
         (for [row rows]
           ^{:key (.-id row)} [:div.version-row
            [:span (or (some-> row .-payload .-name) "未命名草稿")
             [:small (str " · " (.toLocaleString (js/Date. (.-updatedAt row))))]]
            [:div.row-actions
             [:button {:on-click #(drawing-action! db [:recovery/restore row])} "恢复本地草稿"]
             [:button {:on-click #(when (js/confirm "删除这个浏览器中的本地草稿和原文件？")
                                    (rf/dispatch [:recovery/delete row]))} "删除本地副本"]]])
         [:p.hint "没有其他本地恢复草稿。 "]))
     [:h4 "已保存的图纸"]
     [:button {:disabled (get-in db [:remote :drawing-list-loading?])
               :on-click #(rf/dispatch [:remote/load-drawings])} "刷新图纸列表"]
     (when (get-in db [:remote :drawing-list-loading?]) [:p.hint {:role "status"} "正在刷新图纸列表…"])
     (when-let [error (get-in db [:remote :drawing-list-error])]
       [:p.inline-error {:role "alert"} (str "图纸列表刷新失败：" error "；保留上次列表和当前草稿。")])
     (if (seq drawings) (for [item drawings] ^{:key (:id item)} [drawing-row db item])
         [:p.hint "暂无图纸"])
     (when drawing-id
       [:div [:h4 "当前图纸的版本历史"]
        [:button {:disabled (get-in db [:remote :drawing-history-loading?])
                  :on-click #(rf/dispatch [:remote/drawing-history])} "刷新版本历史"]
        (when (get-in db [:remote :drawing-history-loading?]) [:p.hint {:role "status"} "正在刷新版本历史…"])
        (when-let [error (get-in db [:remote :drawing-history-error])]
          [:p.inline-error {:role "alert"} (str "版本历史刷新失败：" error "；保留上次结果。")])
        (for [item drawing-versions] ^{:key (:version item)} [drawing-history-row db item])])]))

(defn- library-history-row
  "显示图例历史版本并提供恢复操作。"
  [db item]
  [:div.version-row
   [:span (str "V" (:version item) " · " (:created_at item)
               (when (:restored_from item) (str " · 恢复自 V" (:restored_from item))))]
   [:button {:disabled (get-in db [:remote :library-busy?])
             :on-click #(library-action! db [:remote/restore-library (:version item)])} "恢复为新版本"]])

(defn library-panel
  "展示服务端图例库的保存、冲突和历史。"
  [db]
  (let [{:keys [library-base library-head library-versions library-message library-conflict? library-busy? library-saved]} (:remote db)
        dirty? (not= (remote/platform-snapshot db) library-saved)]
    [:div.storage-column
     [:h3 "图例库版本"]
     [:div.form-actions
      [:button.primary {:disabled library-busy? :on-click #(rf/dispatch [:remote/save-library false])} "保存图例版本"]
      (when library-base
        [:button {:disabled library-busy? :on-click #(library-action! db [:remote/load-library true])} "使用服务器图例"])
      (when library-conflict?
        [:button {:disabled library-busy? :on-click #(rf/dispatch [:remote/save-library true])} "保留本地并另存版本"])]
     [:p.hint (str (or library-message "正在检查服务端图例")
                   (when library-base (str " · 当前 V" library-base " / 最新 V" library-head))
                   (when dirty? " · 当前图例有未保存修改"))]
     [:h4 "图例版本历史"]
     (if (seq library-versions) (for [item library-versions] ^{:key (:version item)} [library-history-row db item])
         [:p.hint "暂无服务端图例版本"])]))

(defn- review-record
  "展示历史版本关联的逐项 DXF 审核记录。"
  [record]
  (let [review (:review record)]
    [:div.dxf-review-record
     [:div.dxf-review-head [:h3 (str "DXF 审核记录 · V" (:version record))]
      [:button {:on-click #(rf/dispatch [:remote/close-dxf-review])} "关闭"]]
     [:p.hint (str "基线 V" (:base_version review) " · " (:created_at record)
                   " · 审核人：" (or (:reviewer review) "未填写") "（身份未认证）")]
     [:p.hint (str "文件 SHA-256：" (:file_sha256 review))]
     (for [item (:items review)]
       ^{:key (:key item)}
       [:div.dxf-review-item
        [:strong (:description item)]
        [:span.review-decision (if (= "accept" (:decision item)) "采纳变更" "保留服务器内容")]
        [:div.dxf-review-key (:key item)]
        [:details [:summary "查看变更前后"]
         [:pre (str "基线：" (pr-str (:before item)) "\n修改：" (pr-str (:after item)))]]])]))

(defn- reimport-evidence-panel [db]
  (let [{:keys [target loading? error data]} (:reimport-evidence db)
        [id version offset] target]
    (when (and target (= id (get-in db [:remote :drawing-id])))
      [:section.dxf-review-record
       [:div.dxf-review-head [:h3 (str "重导入证据 · V" version)]
        [:button {:on-click #(rf/dispatch [:storage/close-reimport-evidence])} "关闭"]]
       (cond
         loading? [:p {:role "status"} "正在加载证据…"]
         error [:p.error-message {:role "alert"} error]
         data [:div
               [:p.hint (str "基线 V" (:base_version data) " · 模型 " (:model_id data) " · " (:created_at data))]
               [:p.hint (str "源文件 SHA-256：" (:source_sha256 data) " · " (:source_size_bytes data) " 字节")]
               [:p.hint (:note data)]
               [:p.hint (if (:exclusions_recorded data)
                          (str "保存模型与源的差异：" (:exclusions_total data) " 项。")
                          "该旧记录未保存模型与源差异的独立快照。")]
               [:button {:on-click #(rf/dispatch [:storage/reimport-exclusions version 0])} "查看保存模型与源的差异"]
               [:a {:href (str "/api/drawings/" (js/encodeURIComponent id) "/versions/" version "/reimport-source")
                    :download (str "reimport-v" version ".json")} "下载原始 JSON"]
               [:p (str "共 " (:total data) " 项，当前显示第 " (inc offset) "–" (+ offset (count (:items data))) " 项。")]
               [:div.form-actions
                (when (pos? offset) [:button {:on-click #(rf/dispatch [:storage/reimport-evidence version (max 0 (- offset 20))])} "上一页证据"])
                (when (some? (:next_offset data)) [:button {:on-click #(rf/dispatch [:storage/reimport-evidence version (:next_offset data)])} "下一页证据"])]
               (for [item (:items data)]
                 ^{:key (:key item)}
                 [:div.dxf-review-item
                  [:strong (:key item)]
                  [:p.hint (str "源路径：" (or (:source_path item) "无") " · 源字段" (if (:source_present item) "存在" "不存在"))]
                  [:details [:summary "查看完整变更前后"]
                   [:pre (str "之前：" (if (:before_present item) (:before_json item) "不存在")
                              "\n之后：" (if (:after_present item) (:after_json item) "不存在"))]]])])])))

(defn- reimport-exclusions-panel [db]
  (let [{:keys [target loading? error data]} (:reimport-exclusions db)
        [id version offset] target]
    (when (and target (= id (get-in db [:remote :drawing-id]))
               (= [id version] (take 2 (get-in db [:reimport-evidence :target]))))
      [:section.dxf-review-record
       [:div.dxf-review-head [:h3 (str "保存模型与源的工艺差异 · V" version)]
        [:button {:on-click #(rf/dispatch [:storage/close-reimport-exclusions])} "关闭"]]
       (cond
         loading? [:p {:role "status"} "正在加载模型与源的差异…"]
         error [:p.error-message {:role "alert"} error]
         data [:div
               [:p.hint (:note data)]
               (if-not (:recorded data)
                 [:p "该旧版本未记录模型与源的差异快照，请参照原始文件和历史版本核对。"]
                 [:div
                  [:p (str "共 " (:total data) " 项，当前显示 " (count (:items data)) " 项。")]
                  [:div.form-actions
                   (when (pos? offset) [:button {:on-click #(rf/dispatch [:storage/reimport-exclusions version (max 0 (- offset 20))])} "上一页模型与源差异"])
                   (when (some? (:next_offset data)) [:button {:on-click #(rf/dispatch [:storage/reimport-exclusions version (:next_offset data)])} "下一页模型与源差异"])]
                  (for [[index item] (map-indexed vector (:items data))]
                    ^{:key (str offset ":" index)}
                    [:div.dxf-review-item
                     [:strong (:path item)]
                     [:pre (str "已保存：" (if (:before_present item) (js/JSON.stringify (clj->js (:before item))) "不存在")
                                "\n源文件：" (if (:after_present item) (js/JSON.stringify (clj->js (:after item))) "不存在"))]])])])])))

(rf/reg-event-db :storage/close-reimport-exclusions
  (fn [db _] (dissoc db :reimport-exclusions)))

(defn- comparison-panel [db]
  (let [{:keys [target loading? error items]} (:version-comparison db)
        [id base version] target]
    (when (and target (= id (get-in db [:remote :drawing-id])) (= base (get-in db [:remote :drawing-base])))
      [:section.version-comparison
       [:h3 (str "版本差异：V" version " → 当前 V" base)]
       [:p.hint "比较已保存快照，不包含未保存草稿；图面差异不等同工艺变更。"]
       (cond loading? [:p "正在比较…"] error [:p.error-message error]
             (empty? items) [:p "未发现受支持对象和图面字段的差异。"]
             :else [:div [:p (str "发现 " (count items) " 项差异，最多显示前 200 项。")]
                    [:ol (for [[i item] (map-indexed vector (take 200 items))]
                           ^{:key i} [:li [:strong (str (:sheet item) " · " (:kind item) " " (:id item) " · " (:field item))]
                                      [:pre (str "之前：" (pr-str (:before item)) "\n当前：" (pr-str (:after item))) ]])]])])))

(defn panel
  "展示图纸和图例的服务端版本管理。"
  []
  (let [db @(rf/subscribe [:app])]
    [:section.storage-panel
     [:div.section-heading [:div [:h2 "服务端保存与版本"]
                            [:p "保存生成不可变版本；恢复历史会创建新版本。"]]]
     (when-let [pending (get-in db [:remote :pending-confirmation])]
       [:div.confirm-box {:role "alert"}
        [:span (:message pending)]
        [:button.primary {:on-click #(rf/dispatch [:remote/confirm-action])} "确认替换"]
        [:button {:on-click #(rf/dispatch [:remote/cancel-action])} "取消"]])
     [:div.storage-columns [drawing-panel db] [library-panel db]]
     [comparison-panel db]
     [reimport-evidence-panel db]
     [reimport-exclusions-panel db]
     (when-let [record (get-in db [:remote :review-record])] [review-record record])]))
