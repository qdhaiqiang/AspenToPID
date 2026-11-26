(ns aspen-to-pid.ai-symbol
  "可选大模型生成补缺设备图例；服务端严格验证几何，只返回未保存提案，不执行、不入库。"
  (:require [aspen-to-pid.ai-proposal :as ai]
            [aspen-to-pid.api :as api]
            [clojure.data.json :as json]
            [clojure.string :as str]))

(defn- fail! [code message] (throw (ex-info message {:error/code code})))

(def ^:private path-chars #"[MmLlHhVvCcSsQqTtAaZz0-9eE.,+\s-]+")
(def ^:private token-pattern #"[MmLlHhVvCcSsQqTtAaZz]|[-+]?(?:\d+\.?\d*|\.\d+)(?:[eE][-+]?\d+)?")
(def ^:private draw-commands #{"L" "l" "H" "h" "V" "v" "C" "c" "S" "s" "Q" "q" "T" "t" "A" "a"})

(defn- bounded-number? [token]
  (let [value (try (Double/parseDouble token) (catch Exception _ nil))]
    (and value (Double/isFinite value) (<= -24.0 value 168.0))))

(defn valid-symbol-path?
  "校验单条 SVG path：字符白名单、只含已知命令、坐标有界、至少一条绘制命令。"
  [d]
  (boolean
   (and (string? d) (<= 1 (count d) 2000) (re-matches path-chars d)
        (let [tokens (re-seq token-pattern d)
              commands (filter #(re-matches #"[A-Za-z]" %) tokens)]
          (and (some draw-commands commands)
               (<= (count tokens) 800)
               (every? #(or (re-matches #"[A-Za-z]" %) (bounded-number? %)) tokens))))))

(defn- valid-id? [value]
  (and (string? value) (boolean (re-matches #"[A-Za-z0-9][A-Za-z0-9._-]{0,79}" value))))

(defn- validate-input! [body]
  (let [items (get body "items")]
    (when-not (and (map? body) (= #{"items"} (set (keys body)))
                   (vector? items) (<= 1 (count items) 20)
                   (every? (fn [item] (and (map? item) (= #{"kind" "name"} (set (keys item)))
                                            (valid-id? (get item "kind"))
                                            (string? (get item "name"))
                                            (<= 1 (count (str/trim (get item "name"))) 100))) items)
                   (= (count items) (count (distinct (map #(get % "kind") items)))))
      (fail! :invalid "补缺图例请求无效：需要 1 到 20 个不重复的设备类型及名称"))))

(defn- normalize!
  "只接受输入中给定的 kind；校验每条 path，拼接为单个 d；无效项标注 error 而不编造图形。"
  [content items model-name]
  (let [raw (when (and (string? content) (<= (count content) 40000))
              (try (json/read-str content) (catch Exception _ nil)))
        returned (get raw "symbols")]
    (when-not (and (map? raw) (vector? returned))
      (fail! :unavailable "模型响应格式无效"))
    (mapv (fn [item]
            (let [kind (get item "kind") name (str/trim (get item "name"))
                  match (first (filter #(and (map? %) (= kind (get % "kind"))) returned))
                  paths (get match "paths")
                  joined (when (and (vector? paths) (<= 1 (count paths) 6) (every? valid-symbol-path? paths))
                           (str/join " " paths))]
              (if (and joined (<= (count joined) 2000))
                {:kind kind :name name :shape "path" :path joined
                 :source (str "AI 生成（" model-name "），待工程核对")}
                {:kind kind :name name :error "模型未能为该类型生成有效图形，请手工绘制或改用参考图例"})))
          items)))

(defn propose
  "返回经过严格验证的补缺图例提案；不修改、保存或审批任何图例或图纸。"
  [request]
  (api/execute
   (fn []
     (let [body (api/body-json request) _ (validate-input! body)
           config (or (ai/configuration) (fail! :unavailable "尚未配置模型服务"))
           items (get body "items")
           content (ai/request-model config {"symbol_items" (mapv #(select-keys % ["kind" "name"]) items)})]
       (api/json-response 200 {:symbols (normalize! content items (:model config))})))))
