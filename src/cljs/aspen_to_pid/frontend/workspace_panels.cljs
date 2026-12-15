(ns aspen-to-pid.frontend.workspace-panels
  (:require [reagent.core :as r]
            [reagent.hooks :as hooks]))

(def ^:private panels
  {:menu {:label "左侧菜单" :button "菜单" :reopen "展开菜单" :min 132 :max 360 :width 152}
   :chat {:label "AI 会话" :button "绘图会话" :reopen "展开会话" :min 250 :max 720 :width 350}})

(def ^:private storage-key "aspen-workspace-panels-v1")
(defn- clamp [n low high] (max low (min high n)))

(defn- read-preferences []
  (let [saved (try (js->clj (js/JSON.parse (.getItem js/localStorage storage-key)) :keywordize-keys true)
                   (catch :default _ nil))]
    (reduce-kv
     (fn [prefs side {:keys [min max width]}]
       (let [stored (get-in saved [side :width])]
         (assoc prefs side {:open (not (false? (get-in saved [side :open])))
                            :width (if (js/Number.isFinite stored) (clamp (js/Math.round stored) min max) width)})))
     {:drawer (when (#{"menu" "chat"} (:drawer saved)) (:drawer saved))} panels)))

(defonce ^:private preferences (r/atom (read-preferences)))
(defonce ^:private available-width (r/atom (if (exists? js/window) (.-innerWidth js/window) 1200)))

(defn- persist! []
  (try (.setItem js/localStorage storage-key (js/JSON.stringify (clj->js @preferences)))
       (catch :default _ nil)))

(defn- compact? [] (<= @available-width 760))

(defn open? [side]
  (if (compact?) (= (name side) (:drawer @preferences)) (get-in @preferences [side :open])))

(defn set-open! [side show?]
  (if (compact?)
    (swap! preferences assoc :drawer (when show? (name side)))
    (swap! preferences assoc-in [side :open] show?))
  (persist!))

(defn close-compact-menu! []
  (when (and (compact?) (open? :menu)) (set-open! :menu false)))

(defn- panel-id [side] (str "workstation-" (name side)))
(defn- content-id [side] (str (panel-id side) "-body"))
(defn- edge-id [side] (str (panel-id side) "-edge"))
(defn- toggle-id [side] (str (panel-id side) "-toggle"))

(defn toolbar-toggle [side]
  (let [{:keys [label button]} (panels side) expanded? (open? side)]
    [:button.panel-toolbar-toggle {:id (toggle-id side) :type "button" :data-side (name side)
                                   :aria-expanded expanded? :aria-controls (content-id side)
                                   :title (str (if expanded? "收起" "展开") label)
                                   :on-click #(set-open! side (not (open? side)))}
     button]))

(defn- fold! [side]
  (set-open! side false)
  (some-> (.getElementById js/document (edge-id side)) (.focus #js {:preventScroll true})))

(defn- dimensions [tree?]
  (let [room @available-width
        tree-width (if (and tree? (not (compact?))) (min 240 (js/Math.round (* room 0.18))) 0)
        folded-width (if (compact?) 0 32)
        menu-min (if (open? :menu) (get-in panels [:menu :min]) folded-width)
        chat-min (if (open? :chat) (get-in panels [:chat :min]) folded-width)
        budget (if (compact?) (- room 12) (max (+ menu-min chat-min) (- room tree-width 320)))
        menu-width (if (open? :menu) (min (get-in @preferences [:menu :width]) (- budget chat-min)) folded-width)
        chat-width (if (open? :chat) (min (get-in @preferences [:chat :width]) (- budget menu-width)) folded-width)]
    {:tree-width tree-width
     :menu {:width menu-width :max (min (get-in panels [:menu :max]) (- budget chat-width))}
     :chat {:width chat-width :max (min (get-in panels [:chat :max]) (- budget menu-width))}}))

(defn- resizer [side {:keys [width max]}]
  (let [drag (hooks/use-ref nil)
        {:keys [min label]} (panels side)
        direction (if (= side :menu) 1 -1)
        resize! (fn [n] (swap! preferences assoc-in [side :width] (clamp (js/Math.round n) min max)))
        move! (fn [e]
                (when-let [{:keys [id start initial saved]} (.-current drag)]
                  (when (= id (.-pointerId e))
                    (let [delta (- (.-clientX e) start)]
                      (if (zero? delta)
                        (swap! preferences assoc-in [side :width] saved)
                        (resize! (+ initial (* direction delta))))))))
        finish! (fn [e cancel?]
                  (when-let [{:keys [id saved]} (.-current drag)]
                    (when (= id (.-pointerId e))
                      (if cancel? (swap! preferences assoc-in [side :width] saved) (persist!))
                      (set! (.-current drag) nil)
                      (.removeAttribute (.-currentTarget e) "data-dragging"))))]
    [:div.panel-resizer
     {:role "separator" :tab-index 0 :aria-orientation "vertical" :aria-controls (content-id side)
      :aria-label (str "调整" label "宽度") :aria-valuemin min :aria-valuemax max :aria-valuenow width
      :aria-valuetext (str width " 像素") :title (str "拖动调整" label "宽度，也可使用左右方向键")
      :on-pointer-down
      (fn [e]
        (when (and (zero? (.-button e)) (.-isPrimary e) (nil? (.-current drag)))
          (let [el (.-currentTarget e) id (.-pointerId e)]
            (.preventDefault e)
            (.focus el #js {:preventScroll true})
            (.setPointerCapture el id)
            (.setAttribute el "data-dragging" "")
            (set! (.-current drag) {:id id :start (.-clientX e) :initial width :saved (get-in @preferences [side :width])}))))
      :on-pointer-move move!
      :on-pointer-up (fn [e] (move! e) (finish! e false))
      :on-pointer-cancel #(finish! % true)
      :on-lost-pointer-capture #(finish! % false)
      :on-key-down (fn [e]
                     (let [delta (* direction (if (.-shiftKey e) 48 12))
                           target (case (.-key e) "ArrowLeft" (- width delta) "ArrowRight" (+ width delta)
                                        "Home" min "End" max nil)]
                       (cond
                         (some? target) (do (.preventDefault e) (resize! target) (persist!))
                         (= "Enter" (.-key e)) (do (.preventDefault e) (fold! side)))))}]))

(defn- side-panel [side size content]
  (let [expanded? (open? side)
        {:keys [label reopen]} (panels side)
        action (if expanded? (str "收起" label) reopen)]
    [:div.workspace-side {:class (str "side-" (name side) (when-not expanded? " is-folded")) :id (panel-id side)}
     [:div.workspace-panel-body {:id (content-id side) :hidden (not expanded?)}
      content]
     [:div.workspace-panel-edge
      [:button.panel-fold {:id (edge-id side) :type "button" :aria-controls (content-id side)
                           :aria-expanded expanded? :aria-label action :title action
                           :on-click #(set-open! side (not expanded?))}
       [:span.panel-chevron {:aria-hidden true}]
       [:span.panel-tab-label action]]
      (when expanded? [resizer side size])]]))

(defn workstation [menu tree canvas chat inspector]
  (let [ref (hooks/use-ref nil)
        sizes (dimensions (some? tree))]
    (hooks/use-effect
     (fn []
       (let [workspace (.-current ref)
             measure! #(when (pos? (.-clientWidth workspace)) (reset! available-width (.-clientWidth workspace)))
             observer (js/ResizeObserver. measure!)]
         (measure!)
         (.observe observer workspace)
         #(.disconnect observer))) [])
    [:div.workstation {:ref ref :class (when (compact?) "compact-panels")
                       :style {"--menu-width" (str (get-in sizes [:menu :width]) "px")
                               "--chat-width" (str (get-in sizes [:chat :width]) "px")
                               "--tree-width" (str (:tree-width sizes) "px")}}
     [side-panel :menu (:menu sizes) menu]
     tree
     canvas
     [side-panel :chat (:chat sizes) chat]
     inspector
     (when (and (compact?) (:drawer @preferences))
       [:button.panel-backdrop {:type "button" :tab-index -1 :aria-label "关闭侧栏"
                                :on-click #(fold! (keyword (:drawer @preferences)))}])]))
