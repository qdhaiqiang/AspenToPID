(ns aspen-to-pid.frontend.continuous-candidate-ui
  "显式选择单模块进料和产品，不根据名称猜测工艺角色。"
  (:require [reagent.core :as r]
            ["./continuous-candidate.js" :as candidate]))

(defonce ^:private draft (r/atom nil))

(defn applicable?
  "仅对单塔、三条物流的旧版模型展示选择入口。"
  [model]
  (and (contains? #{"0.1.0" "0.2.0"} (:schema_version model))
       (= 1 (count (:units model))) (= "distillation-column" (get-in model [:units 0 :type]))
       (= 3 (count (:streams model)))))

(defn open!
  "从空选择开始，保留选择时的工艺快照用于过期检查。"
  [model]
  (reset! draft {:base model :feed "" :distillate "" :bottoms "" :message nil}))

(defn opened? [] (some? @draft))

(defn panel
  "选择三个互不相同的输入/输出边界，显式调用候选生成。"
  [model on-create]
  (let [form @draft tower (get-in model [:units 0 :id])
        incoming (filter #(and (nil? (:from %)) (= tower (get-in % [:to :unit_id]))) (:streams model))
        outgoing (filter #(and (= tower (get-in % [:from :unit_id])) (nil? (:to %))) (:streams model))
        selection (select-keys form [:feed :distillate :bottoms])
        stale? (not= model (:base form))
        protected (candidate/expansionProtection (clj->js model))
        valid? (and (not stale?) (not protected) (candidate/canExpandSelection (clj->js model) (clj->js selection)))
        chooser (fn [field label streams]
                  [:label.candidate-choice-field label
                   [:select {:value (get form field "") :on-change #(swap! draft assoc field (.. % -target -value) :message nil)}
                    [:option {:value ""} "请选择"]
                    (for [stream streams]
                      ^{:key (:id stream)} [:option {:value (:id stream)} (str (:id stream) " · " (:name stream))])]])]
    [:section.candidate-selection {:aria-label "选择连续精馏候选物流"}
     [:strong "选择典型连续精馏方案"]
     [:p "生成配液罐、泵、冷凝器、回流罐和再沸器候选；设备、接管及控制均待确认。"]
     [chooser :feed "进料" incoming]
     [chooser :distillate "塔顶产品" outgoing]
     [chooser :bottoms "塔底产品" outgoing]
     (when stale? [:p {:role "alert"} "当前工艺已变化，请重新打开选择。"])
     (when protected [:p {:role "alert"} protected])
     (when-let [message (:message form)] [:p {:role "alert"} message])
     [:button {:type "button" :disabled (not valid?)
               :on-click #(try (when (on-create (:base form) selection) (reset! draft nil))
                               (catch :default error (swap! draft assoc :message (.-message error))))}
      "生成连续流程候选"]
     [:button {:type "button" :on-click #(reset! draft nil)} "取消"]]))
