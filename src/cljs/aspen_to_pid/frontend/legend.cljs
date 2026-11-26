(ns aspen-to-pid.frontend.legend
  "编辑、映射和本地保存 P0 示意图例。"
  (:require [aspen-to-pid.frontend.state :as state]
            [clojure.string :as str] [reagent.core :as r]
            [re-frame.core :as rf]
            ["./diagram.js" :as diagram] ["./customer-symbols-v2.js" :as customer-symbols] ["./symbol-fingerprint.js" :as symbol-fingerprint]))

(defn- symbol-preview
  "显示设备图例及自定义矢量图形。"
  [symbol]
  (let [snapshot (when (:geometry_snapshot symbol) (clj->js (:geometry_snapshot symbol)))
        engineering (diagram/engineeringSymbolPath (:shape symbol) snapshot)
        engineering-fill (diagram/engineeringSymbolFilledPath (:shape symbol) snapshot)
        vector-parts (when (and (= "customer-vector" (:shape symbol)) (:vector_snapshot symbol))
                       (js->clj (diagram/customerVectorPrimitives (clj->js (:vector_snapshot symbol))) :keywordize-keys true))]
    [:span.symbol-preview {:style {:background (:color symbol)
                                   :border-radius (if (= "ellipse" (:shape symbol)) "50%" "3px")}}
     (cond
       engineering [:svg {:viewBox (diagram/engineeringSymbolViewBox (:shape symbol) snapshot) :aria-hidden true}
                    ^{:key "stroke"} [:path {:d engineering :fill "none" :stroke "#2d5b7e" :stroke-width 4}]
                    (when engineering-fill ^{:key "fill"} [:path {:d engineering-fill :fill "#2d5b7e" :stroke "none"}])]
       (= "path" (:shape symbol)) [:svg {:viewBox "0 0 144 74" :aria-hidden true}
                                    [:path {:d (:path symbol) :fill "none" :stroke "#2d5b7e" :stroke-width 3}]]
       (seq vector-parts) [:svg {:viewBox "0 0 144 74" :aria-hidden true}
                           (for [[index part] (map-indexed vector vector-parts)]
                             (let [attrs (:attrs part)
                                   element (if (= "text" (:tagName part))
                                             [:text (dissoc attrs :text) (:text attrs)]
                                             [:path attrs])]
                               (with-meta element {:key index})))])]))

(defn- symbol-row
  "显示图例名称、来源和编辑操作。"
  [symbol]
  [:div.symbol-row
   [symbol-preview symbol]
   [:div.symbol-info [:strong (:name symbol)] [:small (:source symbol)]
    [:small (case (get-in symbol [:catalog :usage_declaration :status])
              "project-allowed" (if (= symbol-fingerprint/rendererFingerprint
                                         (get-in symbol [:catalog :usage_declaration :covers :renderer_fingerprint]))
                                  "项目使用：登记方声明允许（未核验）" "项目使用：绘图程序未绑定或已变化，须重新声明")
              "project-restricted" "项目使用：登记方声明不允许"
              "项目使用：未声明")]]
   [:button.link-button {:on-click #(rf/dispatch [:edit-symbol symbol])} "编辑"]
   [:button.link-button.danger {:on-click #(rf/dispatch [:delete-symbol (:id symbol)])} "删除"]])

(defn- mapping-row
  "为一个设备类型选择默认图例。"
  [symbols mapping {:keys [value label]}]
  [:label.mapping-row
   [:span label]
   [:select {:value (get mapping value)
             :on-change #(rf/dispatch-sync [:map-symbol value (.. % -target -value)])}
    (for [symbol (filter #(= value (:kind %)) symbols)]
      ^{:key (:id symbol)} [:option {:value (:id symbol)} (:name symbol)])]])

(defn- form-input
  "展示并更新图例表单中的文本字段。"
  [label field value]
  [:label.form-field [:span label]
   [:input {:value (or value "") :max-length 100
            :on-change #(rf/dispatch-sync [:symbol-field field (.. % -target -value)])}]])

(defn- catalog-input
  "登记可追溯属性；空值仍表示待确认。"
  [catalog field label]
  [:label.form-field [:span label]
   [:input {:value (get catalog field "") :max-length 500
            :on-change #(rf/dispatch-sync [:symbol-catalog-field field (.. % -target -value)])}]])

(defn- symbol-editor
  "编辑单个图例的名称、类型、形状、颜色和来源。"
  [form kinds]
  [:div.symbol-form {:id "symbol-editor"}
   [:h3 (if (:id form) "编辑图例" "新增图例")]
   [form-input "名称" :name (:name form)]
   [:label.form-field [:span "设备类型"]
    [:select {:value (:kind form) :disabled (boolean (:id form))
              :on-change #(rf/dispatch-sync [:symbol-field :kind (.. % -target -value)])}
     (for [{:keys [value label]} kinds] ^{:key value} [:option {:value value} label])]]
   [:p.hint "形状选“自定义矢量路径”可录入新的 SVG path；保存后可作为此类型的图例选项。"]
   (when (or (:geometry_snapshot form) (diagram/freezeSymbolGeometry (:shape form)))
     [:div
      [:p.hint (if (:geometry_snapshot form) "当前预置图例的矢量定义已固定到此草稿。"
                   "当前预置图例仍依赖程序中的矢量定义；历史版本可能随程序变化。")]
      (when (diagram/freezeSymbolGeometry (:shape form))
        [:button {:on-click #(rf/dispatch-sync [:symbol-freeze-geometry])} "固定当前预置图形数据"])
      [:p.hint "固定外形数据和版本 1 的图面端口引线算法；完整渲染程序及工程适用性仍须核对。"]])
   [:div.symbol-live-preview [:span "图例预览"] [symbol-preview form]]
   [:label.form-field [:span "形状"]
    [:select {:value (:shape form) :on-change #(rf/dispatch-sync [:symbol-field :shape (.. % -target -value)])}
     [:option {:value "rect"} "矩形"] [:option {:value "ellipse"} "椭圆"]
     [:option {:value "path"} "自定义矢量路径"]
     (when (:vector_snapshot form) [:option {:value "customer-vector"} "客户内置矢量图形"])
     [:option {:value "pfd-column-profile"} "参考外轮廓精馏塔（内件待定）"] [:option {:value "pfd-column-tall"} "高细精馏塔（内件待定）"] [:option {:value "pfd-column"} "旧版精馏塔示意"] [:option {:value "pfd-exchanger"} "参考换热器"]
     [:option {:value "pfd-exchanger-vertical"} "立式换热器（示意）"]
     [:option {:value "pfd-vessel-horizontal"} "卧式容器（带集液包）"]
     [:option {:value "pfd-pump-generic"} "离心泵（客户图例）"]
     [:option {:value "pfd-pump"} "参考离心泵"] [:option {:value "pfd-vessel"} "参考容器"]]]
   (when (= "path" (:shape form))
     [:label.form-field [:span "SVG 路径（坐标范围 144 × 74）"]
      [:textarea {:value (or (:path form) "") :max-length 2000 :rows 3
                  :placeholder "例如 M 10 37 L 134 37"
                  :on-change #(rf/dispatch-sync [:symbol-field :path (.. % -target -value)])}]])
   (when (= "customer-vector" (:shape form))
     [:div
      [:p.hint "客户图例的可变文字可在此填写；留空表示未填写。图形已随此图例保存。"]
      (for [[index element] (map-indexed vector (get-in form [:vector_snapshot :elements]))
            :when (:field element)]
        ^{:key index}
        [:label.form-field [:span (str "图例文字：" (:field element))]
         [:input {:value (:text element) :max-length 200 :placeholder (or (:default element) "待填写")
                  :on-change #(rf/dispatch-sync [:symbol-vector-text index (.. % -target -value)])}]])])
   [:label.form-field [:span "颜色"]
    [:input {:type "color" :value (:color form)
             :on-change #(rf/dispatch-sync [:symbol-field :color (.. % -target -value)])}]]
   [form-input "来源与说明" :source (:source form)]
   [:h4 "图例登记（待工程审核）"]
   [catalog-input (:catalog form) :asset_version "图例版本"]
   [catalog-input (:catalog form) :drawing_scope "适用图种和范围"]
   [catalog-input (:catalog form) :license "许可及分发限制"]
   [:label.form-field [:span "当前项目使用声明"]
    [:select {:value (get-in form [:catalog :usage_declaration :status] "unconfirmed")
              :on-change #(rf/dispatch-sync [:symbol-usage-declaration (.. % -target -value)])}
     [:option {:value "unconfirmed"} "未声明"]
     [:option {:value "project-restricted"} "登记方声明当前项目不允许使用"]
     [:option {:value "project-allowed"} "登记方声明当前项目允许使用（未核验）"]]]
   [:p.hint "声明绑定已登记的名称、形状选项、路径、端口及依据；修改这些字段后需重新声明。声明记录绘图、CAD 程序和依赖清单指纹；发生变化需重新核对。历史几何未固化，该声明不是授权证明，也不自动允许对外分发。"]
   (when (and (= "project-allowed" (get-in form [:catalog :usage_declaration :status]))
              (not= symbol-fingerprint/rendererFingerprint (get-in form [:catalog :usage_declaration :covers :renderer_fingerprint])))
     [:button {:on-click #(rf/dispatch-sync [:symbol-usage-declaration "project-allowed"])} "重新声明当前项目允许使用（未核验）"])
   [catalog-input (:catalog form) :cad_block "CAD 图块与基点"]
   [catalog-input (:catalog form) :ports "端口与方向说明"]
   [:h4 "图例图面锚点"]
   [:p.hint "只登记已知图形锚点；这是图面坐标，不代表设备实际接管或工程审核通过。"]
   (for [[index port] (map-indexed vector (get-in form [:catalog :port_definitions]))]
     ^{:key index}
     [:div.symbol-port-row
      [:label "锚点编号" [:input {:value (:id port) :max-length 80 :placeholder "例如 inlet-1"
                             :on-change #(rf/dispatch-sync [:symbol-port-field index :id (.. % -target -value)])}]]
      [:label "方向" [:select {:value (:direction port) :on-change #(rf/dispatch-sync [:symbol-port-field index :direction (.. % -target -value)])}
                    [:option {:value "in"} "入口"] [:option {:value "out"} "出口"]]]
      [:label "方位" [:select {:value (:side port) :on-change #(rf/dispatch-sync [:symbol-port-field index :side (.. % -target -value)])}
                    [:option {:value "left"} "左"] [:option {:value "right"} "右"] [:option {:value "top"} "上"] [:option {:value "bottom"} "下"]]]
      [:label "相对偏移" [:input {:type "number" :min 0.05 :max 0.95 :step 0.05 :value (or (:offset port) "")
                              :on-change #(rf/dispatch-sync [:symbol-port-field index :offset (.. % -target -value)])}]]
      [:button {:on-click #(rf/dispatch [:symbol-port-remove index])} "移除锚点"]])
   [:button {:disabled (>= (count (get-in form [:catalog :port_definitions])) 40)
             :on-click #(rf/dispatch [:symbol-port-add])} "添加图面锚点"]
   [:p.hint "登记随图例版本保存，文字记录不等于许可证明或工程审核。"]
   [:div.form-actions
    [:button.primary {:on-click #(rf/dispatch [:save-symbol (str (random-uuid))])} "保存图例"]
    [:button {:on-click #(rf/dispatch [:new-symbol])} "清空"]]])

(defn- type-panel
  "维护自定义类型名称和初始图例，内置类型保持兼容。"
  [db]
  (let [{:keys [id label shape editing?]} (:type-form db)]
    [:section.type-panel
     [:h3 "设备类型维护"]
     [:p.hint "内置类型可直接使用。新增类型后会同时创建一个可编辑的示意图例；类型编码用于导入和版本追溯，创建后不可修改。"]
     [:div.type-fields
      [:label.form-field [:span "类型编码（英文或数字）"]
       [:input {:value (or id "") :max-length 80 :disabled (boolean editing?) :placeholder "例如 filter"
                :on-change #(rf/dispatch-sync [:type/form :id (.. % -target -value)])}]]
      [:label.form-field [:span "类型名称"]
       [:input {:value (or label "") :max-length 100 :placeholder "例如过滤器"
                :on-change #(rf/dispatch-sync [:type/form :label (.. % -target -value)])}]]
      (when-not editing?
        [:label.form-field [:span "初始示意形状"]
         [:select {:value (or shape "rect") :on-change #(rf/dispatch-sync [:type/form :shape (.. % -target -value)])}
          [:option {:value "rect"} "矩形"] [:option {:value "ellipse"} "椭圆"]]])]
     [:div.form-actions
      [:button.primary {:on-click #(rf/dispatch [:type/add (str (random-uuid))])} (if editing? "保存类型名称" "新增设备类型")]
      (when editing? [:button {:on-click #(rf/dispatch [:type/cancel])} "取消编辑类型"])]
     (when (seq (:equipment_types db))
       [:div.custom-types
        [:h4 "自定义类型"]
        (for [entry (:equipment_types db)]
          ^{:key (:id entry)} [:div.custom-type-row
           [:span [:strong (:label entry)] [:small (str " · " (:id entry))]]
           [:div [:button.link-button {:on-click #(rf/dispatch [:type/edit (:id entry)])} "改名称"]
            [:button.link-button.danger {:on-click #(rf/dispatch [:type/delete (:id entry)])} "删除类型"]]])])]))

(defonce ^:private customer-search (r/atom ""))

(defn- customer-symbol-library
  "浏览随应用打包的客户图例；不会在运行时读取 DWG。"
  []
  (let [symbols (js->clj customer-symbols/symbols :keywordize-keys true)
        omitted (js->clj customer-symbols/omitted :keywordize-keys true)
        query (str/lower-case (str/trim @customer-search))]
    [:section.customer-symbol-library {:aria-label "客户内置图例"}
     [:div.customer-library-heading
      [:div
       [:h3 "客户内置图例" [:span.customer-symbol-count (str (count symbols) " 项")]]
       [:p "两份客户图例转换副本的并集已随软件内置，名称和图形均相同的合并；同名不同图形分别保留。"]]
      [:label.customer-symbol-search
       [:span "搜索客户图例"]
       [:input {:type "search" :value @customer-search :placeholder "例如：截止阀、换热器"
                :on-change #(reset! customer-search (.. % -target -value))}]]]
     [:p.customer-library-note
      "点击图例可复制为设备图例草稿，核对名称、属性和图面锚点后保存；仪表与阀门的管线控制关系仍须在“阀门与仪表”中编辑。"]
     (for [[category title] [["block" "阀门、仪表等具名图块"] ["region" "设备及附件图例"]]]
       (let [entries (filter #(= category (if (:category %) "region" "block")) symbols)
             visible (filter #(str/includes? (str/lower-case (:name %)) query) entries)]
         ^{:key category}
         [:section.customer-symbol-group
          [:h4 (str title " · " (count entries) " 项")]
          (if (seq visible)
            [:div.customer-symbol-grid
             (for [{:keys [id name geometry sources] :as entry} visible]
               (let [files (str/join "、" (map #(if (= % 1) "一" "二") (sort (distinct (map :file sources)))))
                     kind (case (:category entry) "容器" "vessel" "换热器" "heat-exchanger" "泵" "pump" "other")]
                 ^{:key id}
                 [:div.customer-symbol-card
                  [symbol-preview {:shape "customer-vector" :vector_snapshot geometry :color "#ffffff"}]
                  [:div.customer-symbol-card-info
                   [:strong name] [:small (str "来源：图例（" files "）")]
                   [:button.link-button
                    {:type "button"
                     :on-click #(do
                                  (rf/dispatch-sync [:edit-symbol {:name name :kind kind :shape "customer-vector" :vector_snapshot geometry :color "#ffffff"
                                                                    :source (str "客户图例（" files "）转换副本，待核对")
                                                                    :catalog {:asset_version "customer-dxf-v2" :drawing_scope "待确认"
                                                                              :license "客户提供，分发范围待确认" :cad_block name
                                                                              :ports "图面锚点待核对" :review_status "unreviewed"}}])
                                  (js/requestAnimationFrame
                                   (fn [] (when-let [editor (.getElementById js/document "symbol-editor")]
                                            (.scrollIntoView editor #js {:block "start"})))))}
                    "复制为设备图例草稿"]]]))]
            [:p.hint "没有匹配的图例。"])]))
     (when (seq omitted)
       [:details.customer-omissions
        [:summary (str "尚未转换的图形（" (count omitted) " 个）")]
        [:p (str/join "、" (map :name omitted))]])]))

(defn- symbol-ai-missing-row
  "一个缺失图例的设备类型及生成入口。"
  [busy? enabled? {:keys [kind name]}]
  [:div.symbol-ai-missing-row
   [:span [:strong name] [:small (str " · " kind)]]
   [:button.link-button {:disabled (or busy? (not enabled?))
                         :on-click #(rf/dispatch [:symbol-ai/generate [{:kind kind :name name}]])} "生成候选图形"]])

(defn- symbol-ai-draft-card
  "一个待核对的 AI 候选图例；错误项只显示原因，不提供入库。"
  [busy? {:keys [kind name path source error]}]
  [:div.symbol-ai-draft
   (if error
     [:p.error-message (str kind "：" error)]
     [:div.symbol-ai-draft-body
      [symbol-preview {:shape "path" :path path :color "#ffffff"}]
      [:div.symbol-ai-draft-fields
       [:label.form-field [:span (str "图例名称（" kind "）")]
        [:input {:value (or name "") :max-length 100
                 :on-change #(rf/dispatch-sync [:symbol-ai/edit-name kind (.. % -target -value)])}]]
       [:small (or source "AI 生成，待工程核对")]]])
   [:div.form-actions
    (when-not error
      [:button.primary {:disabled busy? :on-click #(rf/dispatch [:symbol-ai/accept kind])} "加入图例库并映射"])
    [:button.link-button.danger {:on-click #(rf/dispatch [:symbol-ai/dismiss kind])} "放弃"]]])

(defn- symbol-ai-panel
  "为缺失图例的设备类型生成 AI 候选图形；必须人工核对后才加入图例库，不自动成为客户图例。"
  [db]
  (let [missing (state/missing-symbol-types db)
        drafts (:symbol-ai-drafts db)
        busy? (:symbol-ai-busy? db)
        enabled? (get-in db [:ai-config :enabled])
        acceptable? (some #(and (not (:error %)) (not (str/blank? (str/trim (or (:name %) ""))))) drafts)]
    (when (or (seq missing) (seq drafts) (:symbol-ai-message db))
      [:section.symbol-ai-panel
       [:h3 "AI 生成补缺图例"]
       [:p.hint "设备类型没有图例时，可由模型按公认 P&ID 惯例（ISO 10628 风格）生成候选图形。生成结果不会自动入库：请逐项核对名称与图形后“加入图例库并映射”；来源标注为“AI 生成，待工程核对”，不冒充客户审定图例。"]
       (when-not enabled?
         [:p.hint "尚未配置模型服务，无法生成补缺图例；可在下方手工新增图例。"])
       (when (:symbol-ai-message db) [:p.hint {:role "status"} (:symbol-ai-message db)])
       (when busy? [:p.hint {:role "status"} "正在生成候选图形…"])
       (when (seq missing)
         [:div.symbol-ai-missing
          [:h4 (str "缺失图例的设备类型（" (count missing) "）")]
          (for [item missing] ^{:key (:kind item)} [symbol-ai-missing-row busy? enabled? item])
          (when (> (count missing) 1)
            [:div.form-actions
             [:button {:disabled (or busy? (not enabled?))
                       :on-click #(rf/dispatch [:symbol-ai/generate missing])} "全部为缺失类型生成"]])])
       (when (seq drafts)
         [:div.symbol-ai-drafts
          [:h4 (str "待核对候选（" (count drafts) "）")]
          (for [draft drafts] ^{:key (:kind draft)} [symbol-ai-draft-card busy? draft])
          (when acceptable?
            [:div.form-actions
             [:button.primary {:disabled busy? :on-click #(rf/dispatch [:symbol-ai/accept-all])} "全部加入图例库并映射"]])])])))

(defn panel
  "展示图例库、默认映射和编辑表单。"
  []
  (let [{:keys [symbols mapping symbol-form library-error library-message] :as db} @(rf/subscribe [:app])
        kinds (state/all-kinds db)]
    [:section.legend-panel
     [:div.section-heading [:div [:h2 "图例管理"]
                            [:p "编辑先保存在本地草稿；请在“图纸版本”中保存图例版本。示意图例未经规范审核。"]]]
     (when library-error [:p.error-message {:role "alert"} library-error])
     (when library-message [:p.hint {:role "status"} library-message])
     [customer-symbol-library]
     [type-panel db]
     [symbol-ai-panel db]
     [:div.legend-columns
      [:div [:h3 "设备类型映射"]
       [:p.hint "每个下拉选项来自下方同类型图例；在右侧新增或编辑图例后即可选择。"]
       (for [kind kinds] ^{:key (:value kind)} [mapping-row symbols mapping kind])
       [:h3.list-title "当前设备图例"]
       [:button {:on-click #(rf/dispatch [:install-pfd-symbols])} "添加并使用 PFD 参考图例"]
       (for [symbol symbols] ^{:key (:id symbol)} [symbol-row symbol])]
      [symbol-editor symbol-form kinds]]]))
