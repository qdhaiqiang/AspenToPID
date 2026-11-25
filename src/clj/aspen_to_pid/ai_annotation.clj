(ns aspen-to-pid.ai-annotation
  "只为明确选中的图面文字或线条生成可审阅的模型提案。"
  (:require [aspen-to-pid.ai-proposal :as ai]
            [aspen-to-pid.api :as api]
            [aspen-to-pid.reimport-source :as source]
            [clojure.data.json :as json]
            [clojure.string :as str]))

(defn- invalid! [message] (throw (ex-info message {:error/code :invalid})))

(defn- stated-command [text id kind]
  (let [move (re-matches #"(?i)(?:请)?(?:把|将)?\s*图面(文字|线条)\s+([A-Za-z0-9][A-Za-z0-9._-]{0,79})\s*(?:向|往)?\s*(左|右|上|下)\s*(?:移动|平移|挪动|挪|移)\s*(\d+(?:\.\d+)?)\s*(?:(?:个\s*)?(?:画布单位|像素)|px)?\s*" text)
        edit (re-matches #"(?:请)?(?:把|将)?\s*图面文字\s+([A-Za-z0-9][A-Za-z0-9._-]{0,79})\s*(?:的内容)?\s*(?:改为|改成|修改为)\s*(\S(?:.*\S)?)\s*" text)
        delete (re-matches #"(?:请)?(?:删除|移除)\s*图面(文字|线条)\s+([A-Za-z0-9][A-Za-z0-9._-]{0,79})\s*" text)]
    (cond
      move (let [[_ target target-id direction raw] move
                 distance (try (Double/parseDouble raw) (catch Exception _ ##NaN))]
             (when-not (and (= id target-id) (= kind (if (= target "文字") "text" "polyline"))
                            (Double/isFinite distance) (< 0 distance) (<= distance 10000))
               (invalid! "图面对象、方向或距离不明确"))
             {:operation (if (= kind "text") "move-text" "move-annotation") :kind "annotation" :id id
              :dx (case direction "左" (- distance) "右" distance 0) :dy (case direction "上" (- distance) "下" distance 0)})
      edit (let [[_ target-id value] edit value (str/trim value)]
             (when-not (and (= kind "text") (= id target-id) (<= 1 (count value) 200) (not (re-find #"[\r\n\p{Cntrl}]" value)))
               (invalid! "图面文字或新内容无效"))
             {:operation "edit-text" :kind "annotation" :id id :after value})
      delete (let [[_ target target-id] delete]
               (when-not (and (= id target-id) (= kind (if (= target "文字") "text" "polyline")))
                 (invalid! "图面对象不明确"))
               {:operation "delete" :kind "annotation" :id id})
      :else (invalid! "请明确文字或线条、操作及移动方向和数值"))))

(defn propose [request]
  (api/execute
   #(let [body (api/body-json request) text (get body "text") annotation (get body "annotation")
          id (get annotation "id") kind (get annotation "kind")
          _ (when-not (and (map? body) (= #{"text" "annotation"} (set (keys body)))
                           (string? text) (<= 1 (count text) 300)
                           (map? annotation) (= #{"id" "kind"} (set (keys annotation)))
                           (string? id) (re-matches #"[A-Za-z0-9][A-Za-z0-9._-]{0,79}" id)
                           (contains? #{"text" "polyline"} kind))
              (invalid! "指令或图面对象无效"))
          proposal (stated-command (str/trim text) id kind)
          config (or (ai/configuration) (throw (ex-info "尚未配置模型服务" {:error/code :unavailable})))
          content (ai/request-model config {"text" text "annotation" annotation})
          output (when (and (string? content) (<= (count content) 4096))
                   (try (source/validate-json-text! content) (json/read-str content) (catch Exception _ nil)))]
      (when-not (and (map? output) (= #{"operation" "kind" "id"} (set (keys output)))
                     (= (:operation proposal) (get output "operation")) (= "annotation" (get output "kind"))
                     (= id (get output "id")))
        (invalid! "模型返回的对象或操作与指令不一致"))
      (api/json-response 200 {:proposal proposal}))))
