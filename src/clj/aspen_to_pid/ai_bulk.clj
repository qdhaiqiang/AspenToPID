(ns aspen-to-pid.ai-bulk
  "只分类明确要求的已选设备图面排列，不接收坐标或工艺数据。"
  (:require [aspen-to-pid.ai-proposal :as ai]
            [aspen-to-pid.api :as api]
            [aspen-to-pid.reimport-source :as source]
            [clojure.data.json :as json]
            [clojure.string :as str]))

(defn- invalid! [message] (throw (ex-info message {:error/code :invalid})))

(defn- requested-action [text]
  (let [text (str/trim text)
        move (re-matches #"(?:请\s*)?(?:把|将)?\s*(?:当前)?(?:框选|选中)(?:的)?设备\s*(?:同时|整体)\s*(?:向|往)(上|下|左|右)\s*(?:移动|挪动|挪|移)\s*([1-9]\d{0,4})\s*(?:个)?(?:画布单位|像素)?\s*[。！!]?" text)
        aligned (re-matches #"(?:请\s*)?(?:把|将)?\s*(?:当前)?(?:框选|选中)(?:的)?设备\s*(?:进行|按)?\s*(左对齐|顶部对齐|水平等间距|垂直等间距)\s*[。！!]?" text)]
    (if move
      (let [direction (get {"上" "up" "下" "down" "左" "left" "右" "right"} (second move))
            distance (parse-long (nth move 2))]
        (when (<= distance 10000)
          {:kind :translate :direction direction :distance distance :arrangement (str "translate-" direction "-" distance)}))
      (when-let [arrangement (get {"左对齐" "align-left" "顶部对齐" "align-top" "水平等间距" "space-horizontal" "垂直等间距" "space-vertical"} (second aligned))]
        {:kind :arrange :arrangement arrangement}))))

(defn propose [request]
  (api/execute
   #(let [body (api/body-json request) text (get body "text") ids (get body "selected_ids")
          _ (when-not (and (map? body) (= #{"text" "selected_ids"} (set (keys body)))
                           (string? text) (<= 1 (count text) 300) (vector? ids) (<= 2 (count ids) 200)
                           (= (count ids) (count (set ids)))
                           (every? (fn [id] (and (string? id) (re-matches #"[A-Za-z0-9][A-Za-z0-9._-]{0,79}" id))) ids))
              (invalid! "指令或设备选择无效"))
          action (requested-action text) arrangement (:arrangement action)
          _ (when-not (and action (or (not (contains? #{"space-horizontal" "space-vertical"} arrangement)) (<= 3 (count ids))))
              (invalid! "请明确移动方向和距离或排列方式；等间距至少需要三台设备"))
          config (or (ai/configuration) (throw (ex-info "尚未配置模型服务" {:error/code :unavailable})))
          content (ai/request-model config {"text" text "selected_ids" ids})
          output (when (and (string? content) (<= (count content) 4096))
                   (try (source/validate-json-text! content) (json/read-str content) (catch Exception _ nil)))]
      (when-not (and (map? output)
                     (if (= :translate (:kind action))
                       (and (= #{"operation" "direction" "distance"} (set (keys output)))
                            (= "translate" (get output "operation"))
                            (= (:direction action) (get output "direction"))
                            (= (:distance action) (get output "distance")))
                       (and (= #{"operation" "arrangement"} (set (keys output)))
                            (= "arrange" (get output "operation")) (= arrangement (get output "arrangement")))))
        (invalid! "模型返回的操作与指令不一致"))
      (api/json-response 200 {:proposal {:operation "arrange" :arrangement arrangement :ids ids}}))))
