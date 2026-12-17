(ns aspen-to-pid.frontend.session-ui
  (:require [aspen-to-pid.session-cases :as cases]
            [clojure.string :as str]
            [re-frame.core :as rf]
            [reagent.hooks :as hooks]))

(defn- preview [file]
  (let [[url set-url] (hooks/use-state nil)]
    (hooks/use-effect
     (fn [] (let [value (js/URL.createObjectURL file)]
              (set-url value) (fn [] (js/URL.revokeObjectURL value)))) [file])
    (when url [:img {:src url :alt (.-name file)}])))

(defn material-form [db opening?]
  (let [[draft set-draft] (hooks/use-state (fn [] {:id (str (random-uuid)) :text "" :source "" :images []}))
        [error set-error] (hooks/use-state nil)
        [drag? set-drag] (hooks/use-state false)
        update-field (fn [k v] (set-draft #(assoc % k v)))
        add-files (fn [files]
                    (let [new-files (vec (array-seq files))]
                      (cond
                        (> (+ (count (:images draft)) (count new-files)) 16) (set-error "一次可添加 16 张图片，可分次补充。")
                        (some #(or (not (contains? #{"image/png" "image/jpeg" "image/webp"} (.-type %)))
                                   (> (.-size %) (* 8 1024 1024))) new-files) (set-error "请选择 8 MB 以内的 PNG、JPEG 或 WebP 图片。")
                        :else (do (set-error nil)
                                  (set-draft #(update % :images into (mapv (fn [f] {:key (str (random-uuid)) :file f :purpose ""}) new-files)))))))
        submit (fn []
                 (cond (and (contains? #{"json" "t101"} (:source draft)) (nil? (:file draft))) (set-error "请选择 Aspen JSON 文件。")
                       (and (not opening?) (str/blank? (:text draft)) (empty? (:images draft)) (str/blank? (:source draft))) (set-error "请填写说明或添加资料。")
                       :else (do (set-error nil) (rf/dispatch [:session/material draft]))))]
    [:form.session-form {:on-submit (fn [e] (.preventDefault e) (submit))}
     [:label.session-label [:span (if opening? "任务描述" "补充说明")]
      [:textarea {:rows (if opening? 4 2) :max-length 16000 :value (:text draft)
                  :placeholder (if opening? "写下工艺要求、出图目标，或说明每张图片的用途…" "说明这些资料应如何用于当前图纸…")
                  :on-change #(update-field :text (.. % -target -value))}]]
     [:div.session-upload {:class (when drag? "dragging") :on-drag-over #(do (.preventDefault %) (set-drag true))
                           :on-drag-leave #(set-drag false)
                           :on-drop #(do (.preventDefault %) (set-drag false) (add-files (.. % -dataTransfer -files)))}
      [:label [:strong "＋ 添加参考图片"] [:span "拖入或多选图片"]
       [:input {:type "file" :multiple true :accept "image/png,image/jpeg,image/webp" :aria-label "添加参考图片"
                :on-change #(let [el (.-target %)] (add-files (.-files el)) (set! (.-value el) ""))}]]]
     (when (seq (:images draft))
       [:div.session-thumbs
        (for [[i {:keys [key file purpose]}] (map-indexed vector (:images draft))]
          ^{:key key} [:div.session-thumb [preview file]
                       [:div [:strong (str "图 " (inc i) " · " (.-name file))]
                        [:input {:value purpose :aria-label (str "图 " (inc i) " 的用途") :max-length 300
                                 :placeholder "用途（可选），如图例或布局目标"
                                 :on-change #(let [v (.. % -target -value)] (set-draft (fn [d] (assoc-in d [:images i :purpose] v))))}]]
                       [:button {:type "button" :aria-label (str "移除图 " (inc i))
                                 :on-click #(set-draft (fn [d] (update d :images (fn [rows] (filterv (fn [item] (not= key (:key item))) rows)))))} "×"]])])
     (when-not (:case db)
       [:label.session-label [:span "Aspen 模拟数据"]
        [:select {:value (:source draft) :on-change #(let [value (.. % -target -value)] (set-draft (fn [d] (assoc d :source value :file nil))))}
         [:option {:value ""} "稍后添加模拟数据"]
         [:option {:value "json"} "上传 Aspen 结果 JSON"]
         [:option {:value "t101"} "上传 T101CONT 历史运行 JSON"]
         [:optgroup {:label "选择内置案例"}
          (for [{:keys [value label]} cases/cases] ^{:key value} [:option {:value (str "builtin/" value)} label])]]
        (when (contains? #{"json" "t101"} (:source draft))
          [:input {:type "file" :accept ".json,application/json" :aria-label "Aspen 结果文件"
                   :on-change #(update-field :file (aget (.. % -target -files) 0))}])])
     (when-let [problem (or error (:session-error db) (:error db))] [:p.inline-error {:role "alert"} problem])
     [:div.session-form-foot [:button.primary {:type "submit" :disabled (boolean (:session-request db))}
                              (cond (:session-request db) "正在保存…" opening? "创建会话" :else "发送资料")]]]))

(defn file-url [session file] (str "/api/sessions/" session "/files/" (:id file)))

(defn- locate-links [text by-tag]
  (when (str/starts-with? (or text "") "已应用到草稿，新增 ")
    (for [line (str/split-lines text)
          :let [[tag description] (str/split line #" · " 3)
                items (get by-tag tag) obj (first items)]
          :when (and (= 1 (count items)) (= description (:function obj)))]
      ^{:key tag} [:button.link {:type "button" :on-click #(rf/dispatch [:edit-actions/locate [(:id obj)]])}
                   (str "定位 " tag)])))

(defn message [session {:keys [role kind text source files legacy_sources] :as item} & [by-tag controls]]
  (let [first? (contains? #{"opening" "legacy"} kind)
        images (filter #(not= "application/json" (:media_type %)) files)]
    [:article {:class (str "chat-message " (if (= "user" role) "chat-user" "chat-assistant")
                              (when controls " chat-with-actions"))
               :data-message-id (:id item) :data-kind kind}
     [:strong (cond first? "最初输入" (= kind "material") "补充资料" (= role "user") "我" :else "图纸助手")]
     (when (seq text) [:p text])
     controls
     (when (= "assistant" role) (locate-links text by-tag))
     (when (seq images)
       [:div.chat-images
        (for [[i f] (map-indexed vector images)]
          ^{:key (:id f)} [:a {:href (file-url session f) :target "_blank" :rel "noopener"}
                           [:img {:src (file-url session f) :alt (:name f) :loading "lazy"}]
                           [:span (str "图 " (inc i) " · " (:name f))]
                           (when (seq (:purpose f)) [:small (:purpose f)])])])
     (when-let [file (first (filter #(= "application/json" (:media_type %)) files))]
       [:a.session-file {:href (file-url session file) :download (:name file)}
        (if (str/starts-with? (or source "") "builtin/") (str "内置案例 · " (cases/label (subs source 8)))
            (str "Aspen 数据 · " (:name file)))])
     (when (= kind "legacy")
       [:div (when-let [title (get-in item [:legacy_model :title])] [:p (str "首次工艺数据 · " title)])
        [:a.session-file {:href (str "/api/assets/drawing/" session "/versions/1?branch_model=1") :target "_blank" :rel "noopener"} "查看第一版工艺数据"]
        (for [{:keys [page_id source_format]} legacy_sources]
          ^{:key page_id} [:a.session-file {:href (str "/api/drawings/" session "/versions/1/input-sources/" (js/encodeURIComponent page_id) "/file")}
                            (str "下载首次输入 · " page_id " · " source_format)])])
     (when (and first? (not source) (not= kind "legacy")) [:small.session-source-note "创建时未添加模拟数据"]) ]))

(defn history [db controls]
  (let [id (get-in db [:session :id]) items (:proposal-history db)
        latest (peek items)
        reply-id (when controls (:proposal-reply-id db))
        bound? (and reply-id (some #(and (= reply-id (:id %)) (= "assistant" (:role %))) items))
        notice (not-empty (:proposal-message db))
        by-tag (group-by :tag (filter #(and (= "instrument" (:kind %)) (not= "rejected" (:status %))) (get-in db [:pid :items])))
        ref (hooks/use-ref nil) follow? (hooks/use-ref true)]
    ;; Keep the same scroll container when the reply changes. Expanding a
    ;; drawing or reading earlier messages must not pull the user back down.
    (hooks/use-effect
     (fn []
       (let [el (.-current ref)
             stop #(set! (.-current follow?) false)
             bottom #(when (.-current follow?) (set! (.-scrollTop el) (.-scrollHeight el)))
             observer (js/ResizeObserver. bottom)]
         (set! (.-current follow?) true)
         (.observe observer el)
         (when-let [last-item (.-lastElementChild el)] (.observe observer last-item))
         (doseq [event ["wheel" "touchstart" "pointerdown" "keydown"]]
           (.addEventListener el event stop))
         (bottom)
         (fn []
           (stop)
           (.disconnect observer)
           (doseq [event ["wheel" "touchstart" "pointerdown" "keydown"]]
             (.removeEventListener el event stop)))))
     [id (count items) (:id latest) (:proposal-busy? db) notice])
    [:<> [:div.chat-heading [:strong "AI 绘图会话"]
          [:button {:type "button" :on-click #(when-let [el (.-current ref)] (set! (.-current follow?) false) (set! (.-scrollTop el) 0))} "查看最初输入"]]
     [:div.chat-history {:role "log" :aria-label "会话聊天记录" :ref ref}
      (for [item items
            :let [active? (and bound? (= reply-id (:id item)))
                  ;; During review the interactive rows show the instrument
                  ;; list. Keep the full text in the saved conversation.
                  summary? (and active? (= "ready" (get-in db [:edit-actions :state])))]]
        ^{:key (:id item)} [message id (if summary? (update item :text #(first (str/split-lines %))) item)
                            by-tag (when active? controls)])
      (when (and controls (not bound?))
        [:article.chat-message.chat-assistant.chat-with-actions [:strong "图纸助手"] controls])
      (when (and notice (not= notice (:text latest)))
        [:p.hint {:role "status"} notice])
      (when-let [message (:editor-message db)] [:p.hint {:role "status"} message])
      (when-let [error (:chat-sync-error db)]
        [:div.inline-error {:role "alert"} (str "聊天记录待同步 · " error)
         [:button {:on-click #(rf/dispatch [:session/retry-chat])} "重试同步"]])]]))

(defn toolbar [db]
  (let [id (get-in db [:session :id]) busy? (boolean (or (:session-request db) (get-in db [:remote :drawing-busy?])))]
    [:div.toolbar-actions.session-switch
     [:button.primary {:type "button" :disabled busy? :on-click #(rf/dispatch [:session/navigate :new])} "＋ 新建会话"]
     [:select {:aria-label "切换历史会话" :value (or id "") :disabled busy?
               :on-change #(rf/dispatch [:session/navigate (.. % -target -value)])}
      [:option {:value "" :disabled true} "历史会话"]
      (for [{:keys [id title]} (:sessions db)] ^{:key id} [:option {:value id} title])]]))

(defn home [db legends!]
  [:main.session-home
   [:div.session-intake [:h1 "新建绘图会话"]
    [:p "从工艺要求、参考图或 Aspen 模拟数据开始。"]
    [material-form db true]]
   [:aside.session-recent [:h2 "最近会话"]
    (if (seq (:sessions db))
      (for [{:keys [id title updated_at]} (take 12 (:sessions db))]
        ^{:key id} [:button {:type "button" :on-click #(rf/dispatch [:session/navigate id])}
                    [:strong title] [:small (subs updated_at 0 10)]])
      [:p "已创建的会话会显示在这里。"])
    (when (:session-list-error db) [:button {:on-click #(rf/dispatch [:session/list])} "重新读取会话列表"])
    [:button.platform-legends {:type "button" :on-click legends!} "平台图例管理"]]])
