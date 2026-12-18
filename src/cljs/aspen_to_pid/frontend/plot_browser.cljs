(ns aspen-to-pid.frontend.plot-browser
  "在当前模型上浏览 CAD 纸空间分幅，总图与分幅详图编辑共用图纸模型。"
  (:require [aspen-to-pid.frontend.canvas :as canvas]
            [aspen-to-pid.frontend.pid-canvas :as pid-canvas]
            [aspen-to-pid.frontend.pid :as pid]
            [aspen-to-pid.frontend.sheet-book :as book]
            [reagent.hooks :as hooks]
            ["./plot-book.js" :as plots]))

(defn- plot-request [db kind]
  (let [content (book/content db) sheet (book/current-sheet db) project (get-in db [:drawing_book :project])
        {:keys [drawing-id drawing-base drawing-saved]} (:remote db)
        saved-book (:drawing_book drawing-saved)
        saved-sheet (some #(when (= (:id %) (:id sheet)) %) (:sheets saved-book))
        header (dissoc sheet :snapshot)
        saved? (and drawing-id drawing-base (= kind (or (:kind sheet) "pfd"))
                    (if saved-sheet
                      (and (= content (book/content (:snapshot saved-sheet))) (= header (dissoc saved-sheet :snapshot))
                           (= project (:project saved-book)))
                      (and (nil? saved-book) (= content (book/content drawing-saved)))))]
    (if saved?
      {:kind kind :drawing_id drawing-id :version drawing-base :sheet_id (:id saved-sheet)}
      (cond-> {:kind kind :snapshot content}
        sheet (assoc :project project :sheet (if (= kind (:kind sheet)) header
                                               (assoc (zipmap (keys header) (repeat ""))
                                                      :id (:id sheet) :kind kind :title (if (= kind "pid") "P&ID" "PFD"))))))))

(defn- target-page [pages target]
  (when target
    (or (some #(when (= target (:edit_target %)) %) pages)
        ;; The matrix may split into different bands after its actions change.
        (when (= "interlocks" (:kind target))
          (let [rows (set (:row_ids target)) columns (set (:columns target))
                matches (for [page pages
                              :let [sheet (:edit_target page) shared (count (filter rows (:row_ids sheet)))]
                              :when (pos? shared)]
                          [[(- shared) (- (count (filter columns (:columns sheet))))] page])]
            (second (first (sort-by first matches))))))))

(defn browser [db view]
  (let [kind (case view :drawing "pfd" :pid "pid" nil)
        active? (and kind (not (:input-loading? db))
                     (contains? #{"0.1.0" "0.2.0"} (get-in db [:case :schema_version]))
                     (seq (get-in db [:case :streams])) (or (= "pfd" kind) (:pid db)))
        request (when active? (plot-request db kind))
        scope [(:load-token db) (get-in db [:case :case_id]) (get-in db [:remote :drawing-open-seq])
               (get-in db [:drawing_book :active_id])]
        [cache set-cache] (hooks/use-state {}) [choices set-choices] (hooks/use-state {})
        focus-seq (:canvas-focus-seq db) last-focus (hooks/use-ref focus-seq)
        [retry set-retry] (hooks/use-state 0) [zoom set-zoom] (hooks/use-state nil)
        entry (get cache kind) current? (= request (:request entry))
        pages (when current? (:pages entry)) error (when current? (:error entry))
        choice (let [c (get choices kind)] (when (= scope (:scope c)) c))
        target (:target choice)
        mode (or (:mode choice) (if (or (empty? (:selected db)) (get-in db [:remote :drawing-id])) :edit :paper))
        editing? (= :edit mode) detail? (= :detail mode)
        pause-preview? (contains? #{:edit :detail} (:mode choice))
        code (if target (:code (target-page pages target)) (:code choice))
        index (or (first (keep-indexed #(when (= code (:code %2)) %1) pages))
                  (first (keep-indexed #(when (:process %2) %1) pages)) 0)
        page (get pages index)
        choose! (fn [p]
                  (let [selected (if (string? p) (some #(when (= p (:code %)) %) pages) page)
                        next-choice (cond-> (assoc choice :scope scope :mode (if (string? p) :paper p))
                                      selected (assoc :code (:code selected) :target (:edit_target selected)))]
                    (set-choices #(assoc % kind next-choice))
                    (set-zoom nil)))
        expanded? (= zoom [scope kind (:code page)])]
    (hooks/use-effect
     (fn [] (when (not= focus-seq (.-current last-focus))
              (set! (.-current last-focus) focus-seq)
              (when (and active? (= view :drawing) (:canvas-focus db)) (choose! :edit))))
     [focus-seq view])
    (hooks/use-effect
     (fn []
       (when (and request (not pause-preview?) (not (and current? (seq pages))))
         (let [controller (js/AbortController.) signal (.-signal controller)
               capture (if (= kind "pid") pid-canvas/capture-plot-routes canvas/capture-plot-routes)
               store! (fn [value] (when-not (.-aborted signal)
                                    (set-cache #(assoc % kind (assoc value :request request)))))]
           (-> (plots/loadPages (clj->js request) #(capture db) signal)
               (.then #(store! {:pages (js->clj % :keywordize-keys true)}))
               (.catch #(store! {:error (.-message %)})))
           (fn [] (.abort controller)))))
     [request scope kind pause-preview? retry (:generation db) (:pid-ui-revision db)])
    (when active?
      [:<>
       [:div.plot-toolbar {:role "region" :aria-label (str (if (= kind "pid") "P&ID" "PFD") " 图纸浏览")}
        [:div.plot-modes
         [:button {:type "button" :aria-pressed (boolean editing?) :on-click #(choose! :edit)} "编辑总图"]
         [:button {:type "button" :aria-pressed (= :paper mode) :on-click #(choose! :paper)} "A1 分幅图册"]]
        (cond
          detail?
          [:button {:type "button" :on-click #(choose! :paper)} (str "返回 " (:code choice) " 图页")]

          (seq pages)
          [:<>
           [:select.plot-picker {:aria-label "选择 A1 图页" :value (if editing? "" (:code page))
                                 :on-change #(choose! (.. % -target -value))}
            (when editing? [:option {:value "" :disabled true} "选择图页"])
            (for [p pages] ^{:key (:code p)} [:option {:value (:code p)} (str (:code p) "　" (:title p))])]
           [:span.plot-count (if editing? (str "共 " (count pages) " 张") (str (inc index) " / " (count pages) " 张"))]
           [:button {:type "button" :aria-label "上一张 A1 图纸" :disabled (or editing? (zero? index))
                     :on-click #(choose! (:code (get pages (dec index))))} "上一张"]
           [:button {:type "button" :aria-label "下一张 A1 图纸" :disabled (and (not editing?) (= (inc index) (count pages)))
                     :on-click #(choose! (:code (get pages (if editing? 0 (inc index)))))} "下一张"]
           (when (and (= :paper mode) (:edit_target page))
             [:button {:type "button" :on-click #(choose! :detail)}
              (str (if (pid/detail-editable? db) "编辑" "查看") "本页"
                   (case (get-in page [:edit_target :kind]) "pump" "泵组" "interlocks" "联锁" "详图"))])
           (when-not editing?
             [:button {:type "button" :aria-pressed expanded? :on-click #(set-zoom (when-not expanded? [scope kind (:code page)]))}
              (if expanded? "适应图幅" "放大图纸")])]
          error [:<> [:span.plot-error {:role "alert"} error]
                       [:button {:type "button" :on-click #(do (set-cache (fn [m] (dissoc m kind))) (choose! :paper) (set-retry inc))} "重试分幅"]]
          (not pause-preview?) [:span.plot-status {:role "status"} "正在生成 A1 分幅…"])
       (when (and (= :paper mode) (:min_model_text_mm page))
         [:div.basis-notice (str (:code page) " · A1 模型文字最小高度 " (:min_model_text_mm page)
                                 " mm · 相邻接线 " (count (:cross_references page)) " 项"
                                 (when (< (:min_model_text_mm page) 2.3) " · 低于项目预检目标 2.3 mm，请复核分幅"))
          (when (seq (:cross_references page))
            [:details [:summary "跨页接线索引"]
             (for [[i link] (map-indexed vector (:cross_references page))] ^{:key i} [:p link])])])]
       (when detail?
         [:div.plot-detail-editor {:role "region" :aria-label (str (:code choice) " 分幅编辑")}
          [pid/page-editor db target]])
       (when (= :paper mode)
         [:div.plot-paper {:class (when expanded? "is-zoomed") :role "region" :aria-busy (and (nil? page) (nil? error))
                           :aria-label (if page (str (:code page) " " (:title page)) "A1 图纸")
                           :key (str kind "/" (:code page)) :tab-index 0}
          (when page [:img {:src (str "data:image/svg+xml;base64," (:svg page))
                            :alt (str (:code page) "　" (:title page))}])])])))
