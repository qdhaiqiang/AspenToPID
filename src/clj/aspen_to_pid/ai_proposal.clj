(ns aspen-to-pid.ai-proposal
  "可选大模型名称变更提案；服务端严格验证，不执行模型输出。"
  (:require [aspen-to-pid.api :as api]
            [aspen-to-pid.session-store :as sessions]
            [aspen-to-pid.contract :as contract]
            [aspen-to-pid.branch-topology :as branch-topology]
            [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.net URI]
           [java.net.http HttpClient HttpClient$Redirect HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers]
           [java.time Duration]))

(defn- fail! [code message] (throw (ex-info message {:error/code code})))

(defn configuration
  "仅从环境读取显式配置；禁止将密钥返回客户端。"
  []
  (let [endpoint (System/getenv "ASPEN_AI_ENDPOINT") model (System/getenv "ASPEN_AI_MODEL")
        api-key (System/getenv "ASPEN_AI_API_KEY")]
    (when (and (not (str/blank? endpoint)) (not (str/blank? model)))
      (let [uri (try (URI/create endpoint) (catch Exception _ nil))]
        (when-not (and uri (.getHost uri) (nil? (.getUserInfo uri)) (nil? (.getFragment uri))
                       (or (= "https" (.getScheme uri))
                           (and (= "http" (.getScheme uri)) (contains? #{"localhost" "127.0.0.1" "::1"} (.getHost uri)))))
          (fail! :unavailable "模型地址须为 HTTPS，或本机 HTTP 地址"))
        {:endpoint endpoint :model model :api-key api-key :host (.getHost uri)}))))

(defn status
  "公开是否启用及接收数据的主机，不公开密钥。"
  [_request]
  (api/execute #(let [config (configuration)]
                  (api/json-response 200 (if config {:enabled true :host (:host config) :model (:model config) :proposal_validation_version 3 :edit_actions_version 1}
                                             {:enabled false})))))

(defn- valid-id? [value]
  (and (string? value) (boolean (re-matches #"[A-Za-z0-9][A-Za-z0-9._-]{0,79}" value))))

(defn- validate-input! [body]
  (let [text (get body "text") model (get body "case") entities (get body "entities")
        model-mode? (contains? #{#{"text" "case"} #{"text" "case" "history"}} (set (keys body)))
        entity-mode? (= #{"text" "entities"} (set (keys body)))]
    (when-not (and (map? body) (string? text) (<= 1 (count (str/trim text)) 300)
                   (or (not (contains? body "history"))
                       (and (vector? (get body "history")) (<= (count (get body "history")) 12)
                            (every? #(and (map? %) (= #{"role" "text"} (set (keys %)))
                                          (contains? #{"user" "assistant"} (get % "role"))
                                          (string? (get % "text")) (<= 1 (count (get % "text")) 300)) (get body "history"))))
                   (or (and model-mode? (or (and (contract/legacy-editable-case? model) (contract/valid-case? model))
                                            (and (= "0.3.0" (get model "schema_version"))
                                                 (try (true? (:candidate_contract_ok (branch-topology/check-complete-candidate model)))
                                                      (catch Exception _ false)))))
                       (and entity-mode? (vector? entities) (<= 1 (count entities) 400)
                            (every? (fn [e] (and (map? e) (= #{"kind" "id" "tag" "name"} (set (keys e)))
                                                  (contains? #{"unit" "stream"} (get e "kind"))
                                                  (valid-id? (get e "id"))
                                                  (or (nil? (get e "tag")) (and (string? (get e "tag")) (<= (count (get e "tag")) 80)))
                                                  (string? (get e "name")) (<= 1 (count (get e "name")) 200))) entities)
                            (= (count entities) (count (set (map #(vector (get % "kind") (get % "id")) entities)))))))
      (fail! :invalid "修改指令或工艺对象无效"))))

(defn- model-context
  "仅发送名称、位号、端口和连接，不发送工况、组成或模型元数据。"
  [body]
  (if-let [model (get body "case")]
    {"text" (get body "text")
     "history" (get body "history" [])
     "entities" (vec (concat (map #(assoc (select-keys % ["id" "tag" "name"]) "kind" "unit"
                                            "tag" (get % "tag")) (get model "units"))
                              (map #(assoc (select-keys % ["id" "tag" "name"]) "kind" "stream"
                                            "tag" (get % "tag")) (get model "streams"))
                              (map #(assoc (select-keys % ["id" "name"]) "kind" "junction" "tag" nil)
                                   (get model "junctions"))))
     "topology" {"units" (mapv (fn [unit] {"id" (get unit "id") "ports" (mapv #(select-keys % ["id" "direction"]) (get unit "ports"))}) (get model "units"))
                 "streams" (mapv #(select-keys % ["id" "from" "to"]) (get model "streams"))}}
    body))

(defn- edit-messages [clauses]
  (let [instructions (str "你负责读懂中文工艺改图指令。对每个分句判断用户要做的事。"
                          "改名称或叫法=rename，改变外观图例符号=symbol，装或增加阀门=valve，"
                          "把阀挂接到管线=bind，其他或不清楚=unknown。只输出 actions 数组，分类数量与分句数量一致。")
        examples [["把热交换器的图例换成卧式换热器" ["symbol"]]
                  ["把泵叫作备用泵" ["rename"]]
                  ["在回流泵出口加个阀\n绑定到回流物流" ["valve" "bind"]]
                  ["帮我看看" ["unknown"]]]]
    (into [{:role "system" :content instructions}]
          (concat (mapcat (fn [[text actions]]
                            [{:role "user" :content text}
                             {:role "assistant" :content (json/write-str {:actions actions})}]) examples)
                  [{:role "user" :content (str/join "\n" clauses)}]))))

(defn session-context [db id images?]
  (when-not (and db (string? id))
    (fail! :not-found "找不到当前会话。"))
  (sessions/require-session (:datasource db) id)
  (let [items (sessions/messages (:datasource db) id Long/MAX_VALUE true)
        pictures (filter #(clojure.string/starts-with? (:media_type %) "image/") (mapcat :files items))]
    (when (and images? (> (reduce + 0 (map :size pictures)) (* 32 1024 1024)))
      (fail! :too-large "会话图片合计超过 32 MB，请选择模型文字模式使用图片说明。"))
    (cond-> {"session_materials" (mapv (fn [m] (-> (select-keys m [:id :kind :text :source])
                                                    (assoc :files (mapv #(select-keys % [:id :name :purpose :media_type]) (:files m))))) items)}
      (and images? (seq pictures))
      (assoc "reference_images"
             (mapv (fn [f] (let [raw (:content (sessions/read-file db id (:id f)))]
                             {:type "image_url" :image_url {:url (str "data:" (:media_type f) ";base64,"
                                                                      (.encodeToString (java.util.Base64/getEncoder) raw))}})) pictures)))))

(defn- user-content [input]
  (let [text (json/write-str (dissoc input "reference_images") :escape-unicode false)]
    (if-let [images (seq (get input "reference_images"))]
      (into [{:type "text" :text text}] images) text)))

(defn request-model
  "调用用户配置的 OpenAI 兼容聊天接口；限制时间和返回大小。"
  [config input]
  (let [client (-> (HttpClient/newBuilder) (.connectTimeout (Duration/ofSeconds 10)) (.followRedirects HttpClient$Redirect/NEVER) .build)
        messages (if-let [clauses (get input "clauses")]
                   (edit-messages clauses)
                   [{:role "system" :content (cond
                                            (contains? input "reference_question")
                                            "你是工艺绘图会话的资料助手。按用户的问题，引用各条原文或图片文件名说明适用的图例、布局参考、目标和值得核对的差异。区分设计目标和模拟事实。看不到原图时只用图片说明。示例中的设备、连接、控制关系应作为待核对项。返回 JSON 对象，answer 字段为简短中文答复。"
                                            (contains? input "symbol_items")
                                            (str "你是 PFD 设备示意图生成器，按公认 P&ID 惯例（ISO 10628 风格）为设备类型画简洁的描边轮廓。"
                                                 "坐标系宽 144、高 74，原点在左上角，横向 0 到 144、纵向 0 到 74。"
                                                 "只画外轮廓和必要的示意线条，不填充、不写文字、不标尺寸、不画接口接管。"
                                                 "对每个输入设备返回 1 到 6 条 SVG path；只返回 JSON："
                                                 "{\"symbols\":[{\"kind\":\"输入给定的 kind\",\"paths\":[\"M ... Z\"]}]}。"
                                                 "paths 只能包含 M L H V C S Q T A Z 命令与数字，坐标必须落在 0 到 144（横）或 0 到 74（纵）范围内。"
                                                 "kind 必须原样使用输入值，不得新增或改写设备类型；无法绘制时对该 kind 返回空 paths。")
                                            (contains? input "selected_ids")
                                            (str "你是选中设备图面排列的意图分类器，只返回 JSON，禁止添加字段。"
                                                 "明确要求左对齐返回 {\"operation\":\"arrange\",\"arrangement\":\"align-left\"}；"
                                                 "顶部对齐返回 align-top，水平等间距返回 space-horizontal，垂直等间距返回 space-vertical。"
                                                 "明确要求整体移动时返回 {\"operation\":\"translate\",\"direction\":\"right\",\"distance\":50}，direction 为 up、down、left 或 right，distance 是明确整数。"
                                                 "不明确时返回 {\"operation\":\"unsupported\"}；不要计算坐标或推断工艺连接。")
                                            (contains? input "annotation")
                                            (str "你是图面文字与线条的修改意图分类器。只能使用提供的 annotation.id；不要执行操作或生成距离。"
                                                 "只能返回 JSON：{\"operation\":\"move-text\"或\"move-annotation\"或\"edit-text\"或\"delete\",\"kind\":\"annotation\",\"id\":\"提供的精确 ID\"}。"
                                                 "文字移动返回 move-text，线条移动返回 move-annotation，文字内容修改返回 edit-text，删除返回 delete；不明确返回 {\"operation\":\"unsupported\"}。")
                                            :else (str (slurp (io/resource "ai/pfd-policy.txt")) "\n"
                                                 "session_materials 包含本会话的最初要求、参考图、用途说明和目标。图片按资料中的顺序提供。将这些作为设计参考，不把样图当作已确认的工艺关系。你是图纸修改提案解析器。history 是近期对话，仅作理解背景；只执行当前 text 中明确的修改。只能从当前提供的设备、物流或连接点中选择对象；"
                                                 "只返回 JSON：{\"operation\":\"rename\",\"kind\":\"unit\"或\"stream\",\"id\":\"精确ID\",\"name\":\"新名称\"}。"
                                                 "用户要求将一个设备放在另一个设备的上方、下方、左侧或右侧时，返回 {\"operation\":\"relative\",\"kind\":\"unit\",\"id\":\"目标ID\",\"reference_id\":\"参照ID\",\"direction\":\"above/below/left/right\"}；按名称或位号识别，不能猜测对象。"
                                                 "用户要求一个设备跟另一个设备靠近或紧挨着时，返回 {\"operation\":\"near\",\"kind\":\"unit\",\"id\":\"目标ID\",\"reference_id\":\"参照ID\"}，不推断工艺连接。"
                                                 "设备平移仅在用户明确给出方向和数值距离时返回 {\"operation\":\"move\",\"kind\":\"unit\",\"id\":\"精确ID\",\"dx\":数字,\"dy\":数字}，右下为正，单位为画布像素。"
                                                 "用户明确要求平移指定连接点时，只返回 {\"operation\":\"move-junction\",\"kind\":\"junction\",\"id\":\"精确连接点ID\"}；方向和距离由系统从原话解析。"
                                                 "用户明确要求平移指定物流的图外输入或输出连接符时，只返回 {\"operation\":\"move-boundary\",\"kind\":\"stream\",\"id\":\"精确物流ID\",\"side\":\"in\"或\"out\"}；位移由系统从原话解析，不得猜测。"
                                                 "用户明确要求物流恢复自动走线时，只返回 {\"operation\":\"route-reset\",\"kind\":\"stream\",\"id\":\"精确物流ID\"}。"
                                                 "用户明确指定物流折点坐标时，只返回 {\"operation\":\"route-vertices\",\"kind\":\"stream\",\"id\":\"精确物流ID\"}；坐标由系统从用户原文解析，不得自行生成。"
                                                 "用户明确指定新位号时返回 {\"operation\":\"set-tag\",\"kind\":\"unit\"或\"stream\",\"id\":\"精确ID\",\"tag\":\"新位号\"}，明确清空时 tag 为 null。用户明确指定物流标注偏移时返回 {\"operation\":\"label-offset\",\"kind\":\"stream\",\"id\":\"精确ID\",\"offset\":数字}。"
                                                 "用户明确要求新增设备或物流时，只返回 {\"operation\":\"add\",\"kind\":\"unit\"或\"stream\",\"id\":\"明确给出的新ID\"}；其余字段只从明确指令解析。"
                                                 "用户明确要求删除指定现有设备或物流时返回 {\"operation\":\"delete\",\"kind\":\"unit\"或\"stream\",\"id\":\"精确ID\"}，不要推测删除关联对象。"
                                                 "禁止猜测移动距离。用户明确给出来源和去向端口时，物流重连返回 {\"operation\":\"reconnect\",\"kind\":\"stream\",\"id\":\"精确物流ID\",\"from\":端点或null,\"to\":端点或null}，端点是 {\"unit_id\":\"设备ID\",\"port_id\":\"端口ID\"}，null 表示边界。不能猜测端点。无法确定时返回 {\"operation\":\"unsupported\"}。不要编造连接、工艺参数或设备。"))}
                  {:role "user" :content (user-content input)}])
        payload (json/write-str (cond-> {:model (:model config) :messages messages :temperature 0}
                                  (= "api.deepseek.com" (:host config))
                                  (assoc :response_format {:type "json_object"} :thinking {:type "disabled"} :max_tokens 1024)
                                  (contains? input "symbol_items")
                                  (assoc :max_tokens 4096)
                                  (contains? input "clauses")
                                  (assoc :max_tokens 96 :response_format
                                    (cond-> {:type "json_object"}
                                      (and (= "aspen-qwen2.5-1.5b" (:model config))
                                           (contains? #{"127.0.0.1" "localhost" "::1"} (:host config)))
                                      (assoc :schema {:type "object" :required ["actions"] :additionalProperties false
                                        :properties {:actions {:type "array" :minItems (count (get input "clauses"))
                                          :maxItems (count (get input "clauses"))
                                          :items {:enum ["rename" "symbol" "valve" "bind" "unknown"]}}}})))))
        builder (-> (HttpRequest/newBuilder (URI/create (:endpoint config)))
                    (.timeout (Duration/ofSeconds 30)) (.header "Content-Type" "application/json")
                    (.POST (HttpRequest$BodyPublishers/ofString payload)))
        _ (when-not (str/blank? (:api-key config)) (.header builder "Authorization" (str "Bearer " (:api-key config))))
        response (try (.send client (.build builder) (HttpResponse$BodyHandlers/ofInputStream))
                      (catch Exception _ (fail! :unavailable "模型服务连接失败或超时")))]
    (when-not (= 200 (.statusCode response))
      (.close (.body response))
      (fail! :unavailable (case (.statusCode response)
                            401 "模型认证失败，请检查 API 密钥"
                            402 "模型账户余额不足"
                            429 "模型请求达到速率或并发限制，请稍后重试"
                            "模型服务返回错误，请检查服务配置")))
    (with-open [body (.body response)]
      (let [bytes (.readNBytes body 65537)]
        (when (> (alength bytes) 65536) (fail! :unavailable "模型响应过大"))
        (try (get-in (json/read-str (String. bytes java.nio.charset.StandardCharsets/UTF_8)) ["choices" 0 "message" "content"])
             (catch Exception _ (fail! :unavailable "模型响应格式无效")))))))

(defn- mentions? [text value]
  (and (string? text) (string? value) (not (str/blank? value))
       (str/includes? (str/upper-case text) (str/upper-case value))))

(defn- mentioned-entity? [text entity]
  (or (mentions? text (get entity "id")) (mentions? text (get entity "tag"))))

(defn- resolve-unit-phrase [entities phrase]
  (let [needle (-> phrase str/trim (str/replace #"的$" "") str/trim str/upper-case)
        units (filter #(= "unit" (get % "kind")) entities)
        exact (filter #(some (fn [v] (and (string? v) (= needle (str/upper-case v)))) [(get % "id") (get % "tag") (get % "name")]) units)
        matches (if (seq exact) exact (when (>= (count needle) 1)
                                       (filter #(str/includes? (str/upper-case (get % "name")) needle) units)))]
    (when (= 1 (count matches)) (first matches))))

(defn- stated-move? [text entities id dx dy]
  (when-let [[_ target direction distance]
             (re-matches #"(?i)(?:请\s*)?(?:把|将)?\s*(?:设备\s*)?(.+?)\s*(?:向|往)?\s*(左|右|上|下)\s*(?:移动|平移|挪动|挪|移)\s*(\d+(?:\.\d+)?)\s*(?:(?:个\s*)?(?:画布单位|像素)|px)?\s*[。！!]?" (str/trim text))]
    (let [needle (str/upper-case (str/trim target))
          hits (filter (fn [entity]
                         (and (= "unit" (get entity "kind"))
                              (some #(and (string? %) (= needle (str/upper-case %)))
                                    [(get entity "id") (get entity "tag") (get entity "name")]))) entities)
          n (try (Double/parseDouble distance) (catch Exception _ nil))]
      (and (= 1 (count hits)) (= id (get (first hits) "id")) n (pos? n)
           (case direction
             "左" (and (= (double dx) (- n)) (zero? dy))
             "右" (and (= (double dx) n) (zero? dy))
             "上" (and (= (double dy) (- n)) (zero? dx))
             "下" (and (= (double dy) n) (zero? dx)) false)))))

(defn- stated-junction-move [text]
  (when-let [[_ target direction distance]
             (re-matches #"(?i)(?:请\s*)?(?:把|将)?\s*连接点\s*(.+?)\s*(?:向|往)?\s*(左|右|上|下)\s*(?:移动|平移|挪动|挪|移)\s*(\d+(?:\.\d+)?)\s*(?:(?:个\s*)?(?:画布单位|像素)|px)?\s*[。！!]?" (str/trim text))]
    (let [n (try (Double/parseDouble distance) (catch Exception _ nil))]
      (when (and n (Double/isFinite n) (< 0 n) (<= n 10000))
        {:target (str/trim target)
         :dx (case direction "左" (- n) "右" n 0)
         :dy (case direction "上" (- n) "下" n 0)}))))

(defn- stated-rename? [text entities kind id new-name]
  (when-let [[_ type target name]
             (re-matches #"(?:请)?(?:把|将)?\s*(设备|物流)?\s*(.+?)\s*(?:的)?\s*名称\s*(?:改为|修改为|改成)\s*(\S(?:.*\S)?)\s*" (str/trim text))]
    (let [needle (str/upper-case (str/trim target))
          matches (filter (fn [entity]
                            (and (or (nil? type) (= kind (get entity "kind")))
                                 (some #(and (string? %) (= needle (str/upper-case %)))
                                       [(get entity "id") (get entity "tag") (get entity "name")]))) entities)]
      (and (not (re-find #"[，,。；;！？!?\n]|同时|并且|然后|接着|顺便|另外|还要|也要|再(?:帮|把|将|给|换|改|移|向|往|加|设|检查)|并(?:把|将|给|换|改|移|向|往|加|设|绑定)" name))
           (or (nil? type) (= type (if (= kind "unit") "设备" "物流")))
           (= 1 (count matches)) (= kind (get (first matches) "kind")) (= id (get (first matches) "id")) (= name new-name)))))

(defn- exact-identifier? [entities kind id target]
  (let [needle (some-> target str/upper-case)
        matches (when needle
                  (filter #(and (or (nil? kind) (= kind (get % "kind")))
                                (some (fn [v] (and (string? v) (= needle (str/upper-case v))))
                                      [(get % "id") (get % "tag")])) entities))]
    (and (= 1 (count matches)) (= id (get (first matches) "id")))))

(defn- stated-boundary-move [text]
  (when-let [[_ target boundary direction raw]
             (or (re-matches #"(?i)(?:请\s*)?(?:把|将)?\s*物流\s*(.+?)\s*的\s*(输入|输出)(?:边界|连接符)\s*(?:向|往)?\s*(左|右|上|下)\s*(?:移动|平移|挪动|挪|移)\s*(\d+(?:\.\d+)?)\s*(?:(?:个\s*)?(?:画布单位|像素)|px)?\s*[。！!]?" (str/trim text))
                 (re-matches #"(?i)(?:请\s*)?(?:把|将)?\s*物流\s*([A-Za-z0-9][A-Za-z0-9._-]{0,79})\s*(输入|输出)(?:边界|连接符)\s*(?:向|往)?\s*(左|右|上|下)\s*(?:移动|平移|挪动|挪|移)\s*(\d+(?:\.\d+)?)\s*(?:(?:个\s*)?(?:画布单位|像素)|px)?\s*[。！!]?" (str/trim text)))]
    (let [n (try (Double/parseDouble raw) (catch Exception _ nil))]
      (when (and n (Double/isFinite n) (< 0 n) (<= n 10000))
        {:target target :side (if (= boundary "输入") "in" "out")
         :dx (case direction "左" (- n) "右" n 0)
         :dy (case direction "上" (- n) "下" n 0)}))))

(defn- stated-tag? [text entities kind id tag]
  (when-let [[_ type target value]
             (re-matches #"(?i)(?:请)?(?:把|将)?\s*(设备|物流)?\s*([A-Za-z0-9][A-Za-z0-9._-]{0,79})\s*(?:的)?\s*位号\s*(?:设为|改为|修改为|改成)\s*(待定|[A-Za-z0-9][A-Za-z0-9._-]{0,79})\s*" (str/trim text))]
    (and (or (nil? type) (= type (if (= kind "unit") "设备" "物流")))
         (exact-identifier? entities kind id target)
         (or type (exact-identifier? entities nil id target))
         (= tag (when-not (= value "待定") value)))))

(defn- stated-offset? [text entities id offset]
  (when-let [[_ target raw]
             (re-matches #"(?i)(?:请)?(?:把|将)?\s*(?:物流)?\s*([A-Za-z0-9][A-Za-z0-9._-]{0,79})\s*(?:的)?\s*标注偏移(?:量)?\s*(?:设为|改为|设置为)\s*([+-]?\d+(?:\.\d+)?)\s*(?:像素|px)?\s*" (str/trim text))]
    (and (exact-identifier? entities "stream" id target)
         (try (= (Double/parseDouble raw) (double offset)) (catch Exception _ false)))))

(defn- stated-route [text]
  (when-let [[_ target raw] (re-matches #"(?i)(?:把|将)?\s*物流\s*([A-Za-z0-9][A-Za-z0-9._-]{0,79})\s*(?:的)?\s*折点\s*(?:设为|改为|设置为)\s*(.+?)\s*[。！!]?" (str/trim text))]
    (let [parts (str/split raw #"\s*(?:;|；|和)\s*")
          points (mapv (fn [part]
                         (when-let [[_ x y] (re-matches #"\s*([+-]?\d+(?:\.\d+)?)\s*[,，]\s*([+-]?\d+(?:\.\d+)?)\s*" part)]
                           (try (let [x (Double/parseDouble x) y (Double/parseDouble y)]
                                  (when (and (Double/isFinite x) (Double/isFinite y) (<= -1000000 x 1000000) (<= -1000000 y 1000000))
                                    {"x" x "y" y}))
                                (catch Exception _ nil)))) parts)]
      (when (and (<= 1 (count points) 20) (every? some? points)) {:target target :vertices points}))))

(defn- stated-reconnect? [text entities id from to]
  (when-let [[_ target raw-from raw-to]
             (re-matches #"(?i)(?:请)?(?:把|将|重连)?\s*(?:物流)?\s*([A-Za-z0-9][A-Za-z0-9._-]{0,79})\s*(?:从|由)\s*(界外|边界|外部|[A-Za-z0-9._-]+[/.:][A-Za-z0-9._-]+)\s*(?:改接|接到|接至|到|至|向)\s*(界外|边界|外部|[A-Za-z0-9._-]+[/.:][A-Za-z0-9._-]+)\s*" (str/trim text))]
    (let [matches-endpoint? (fn [raw endpoint]
                              (if (contains? #{"界外" "边界" "外部"} raw)
                                (nil? endpoint)
                                (and endpoint (valid-id? (get endpoint "unit_id")) (valid-id? (get endpoint "port_id"))
                                     (boolean (re-matches (re-pattern (str "(?i)" (java.util.regex.Pattern/quote (get endpoint "unit_id"))
                                                                           "[/.:]" (java.util.regex.Pattern/quote (get endpoint "port_id")))) raw)))))]
      (and (exact-identifier? entities "stream" id target)
           (matches-endpoint? raw-from from) (matches-endpoint? raw-to to)))))

(defn- normalize-result! [content entities model text]
  (let [raw (when (and (string? content) (<= (count content) 4096))
              (try (json/read-str content) (catch Exception _ nil)))
        operation (get raw "operation") kind (get raw "kind") id (get raw "id") new-name (get raw "name")
        dx (get raw "dx") dy (get raw "dy")
        hits (filter #(and (= kind (get % "kind")) (= id (get % "id"))) entities)
        delta? (fn [v] (and (number? v) (Double/isFinite (double v)) (<= -10000 v 10000)))]
    (when (and (= "0.3.0" (get model "schema_version"))
               (not (contains? #{"move" "move-boundary" "move-junction" "route-reset" "route-vertices" "relative" "near" "label-offset" "rename" "set-tag"} operation)))
      (fail! :invalid "支路模型目前仅支持经核对的名称、位号、图面位置与路线提案"))
    (when (= operation "unsupported") (fail! :invalid "模型无法将该请求转为受支持的修改"))
    (when-not (and (map? raw) (or (contains? #{"unit" "stream"} kind)
                                      (and (= "move-junction" operation) (= "junction" kind)
                                           (= "0.3.0" (get model "schema_version")))) (valid-id? id)
                   (cond (= operation "add") (and model (empty? hits) (mentions? text id))
                         (contains? #{"relative" "near"} operation) (and model (= 1 (count hits)))
                         (= operation "move") (and (= 1 (count hits)) (delta? dx) (delta? dy)
                                                   (stated-move? text entities id dx dy))
                         (= operation "rename") (and (= 1 (count hits)) (stated-rename? text entities kind id new-name))
                         (contains? #{"route-reset" "move-boundary"} operation) (and (= "stream" kind) model (= 1 (count hits)))
                         (= "move-junction" operation) (and (= "junction" kind) model (= 1 (count hits)))
                         :else (and (= 1 (count hits)) (mentioned-entity? text (first hits)))))
      (fail! :invalid "模型返回的提案对象无效"))
    (cond
      (and (= operation "rename") (= #{"operation" "kind" "id" "name"} (set (keys raw)))
           (string? new-name) (= new-name (str/trim new-name)) (<= 1 (count new-name) 100)
           (not (re-find #"[\r\n\p{Cntrl}]" new-name)) (mentions? text new-name) (not= new-name (get (first hits) "name")))
      {:operation "rename" :kind kind :id id :before (get (first hits) "name") :after new-name}

      (and (= operation "near") (= kind "unit") model
           (= #{"operation" "kind" "id" "reference_id"} (set (keys raw))))
      (let [match (re-matches #"(?:请|把|将)?\s*(.+?)\s*(?:跟|和|与)\s*(.+?)\s*(?:应该|需要|要|请|尽量|可以)\s*(?:是|更|再)?\s*(?:紧挨着|挨着|靠近|近一些|近一点)(?:[，,]\s*不应该离这么远)?\s*[。！!]?" (str/trim text))
            target (when match (resolve-unit-phrase entities (nth match 1)))
            reference (when match (resolve-unit-phrase entities (nth match 2)))]
        (when-not (and target reference (not= (get target "id") (get reference "id"))
                       (= id (get target "id")) (= (get raw "reference_id") (get reference "id")))
          (fail! :invalid "靠近的设备不唯一，请使用设备名称、ID 或位号"))
        {:operation "near" :kind "unit" :id id :reference_id (get reference "id")})

      (and (= operation "relative") (= kind "unit") model
           (= #{"operation" "kind" "id" "reference_id" "direction"} (set (keys raw))))
      (let [match (re-matches #"(?:请)?(?:把|将)\s*(?:设备)?\s*(.+?)\s*(?:放到|放在|移到|移动到|摆在|调整到)\s*(?:设备)?\s*(.+?)\s*(?:的)?\s*(上方|下方|左侧|右侧|左边|右边|上面|下面)\s*[。！!]?" (str/trim text))
            target (when match (resolve-unit-phrase entities (nth match 1)))
            reference (when match (resolve-unit-phrase entities (nth match 2)))
            dir (when match (get {"上方" "above" "上面" "above" "下方" "below" "下面" "below" "左侧" "left" "左边" "left" "右侧" "right" "右边" "right"} (nth match 3)))]
        (when-not (and target reference (not= (get target "id") (get reference "id"))
                       (= id (get target "id")) (= (get raw "reference_id") (get reference "id")) (= (get raw "direction") dir))
          (fail! :invalid "相对布局对象不唯一或方向不明确，请使用设备名称、ID 或位号"))
        {:operation "relative" :kind "unit" :id id :reference_id (get reference "id") :direction dir})

      (and (= operation "add") model (= #{"operation" "kind" "id"} (set (keys raw))))
      (let [unit-match (when (= kind "unit")
                         (re-matches #"新增设备\s+([A-Za-z0-9][A-Za-z0-9._-]{0,79})\s+名称\s+(.+?)\s+类型\s+([A-Za-z0-9][A-Za-z0-9._-]{0,79})\s+入口\s+([A-Za-z0-9][A-Za-z0-9._-]{0,79})\s+(左|右|上|下)\s+出口\s+([A-Za-z0-9][A-Za-z0-9._-]{0,79})\s+(左|右|上|下)" (str/trim text)))
            stream-match (when (= kind "stream")
                           (re-matches #"新增物流\s+([A-Za-z0-9][A-Za-z0-9._-]{0,79})\s+名称\s+(.+?)\s+从\s+(界外|[A-Za-z0-9._-]+/[A-Za-z0-9._-]+)\s+到\s+(界外|[A-Za-z0-9._-]+/[A-Za-z0-9._-]+)" (str/trim text)))
            side {"左" "left" "右" "right" "上" "top" "下" "bottom"}
            point (fn [v] (when-not (= v "界外") (let [[u p] (str/split v #"/" 2)] {"unit_id" u "port_id" p})))
            manual {"origin" "manual" "source_reference" "用户绘图编辑"}
            edit (cond
                   unit-match {"action" "add-unit" "id" (nth unit-match 1) "name" (nth unit-match 2) "type" (nth unit-match 3)
                               "ports" [{"id" (nth unit-match 4) "direction" "in" "side" (get side (nth unit-match 5))}
                                        {"id" (nth unit-match 6) "direction" "out" "side" (get side (nth unit-match 7))}]}
                   stream-match {"action" "add-stream" "id" (nth stream-match 1) "name" (nth stream-match 2)
                                 "from" (point (nth stream-match 3)) "to" (point (nth stream-match 4))})
            item (cond
                   unit-match (-> (select-keys edit ["id" "name" "type" "ports"])
                                  (assoc "field_provenance" {"name" manual "type" manual})
                                  (update "ports" #(mapv (fn [p] (assoc p "field_provenance" {"side" manual})) %)))
                   stream-match (assoc (select-keys edit ["id" "name" "from" "to"]) "temperature_k" nil "pressure_pa_abs" nil
                                       "mass_flow_kg_h" nil "mass_fractions" nil "field_provenance" {"name" manual "from" manual "to" manual}))
            collection (if (= kind "unit") "units" "streams")
            candidate (when item (-> model (update collection conj item) (assoc "schema_version" "0.2.0")))]
        (when-not (and edit (= id (get edit "id")) (contract/valid-case? candidate))
          (fail! :invalid "新增指令不完整、端口无效或 ID 已存在"))
        {:operation "add" :kind kind :id id :before nil :after item :edit edit})

      (and (= operation "delete") model (= #{"operation" "kind" "id"} (set (keys raw))))
      (let [match (re-matches #"(?:删除|移除)\s*(设备|物流)\s*([A-Za-z0-9][A-Za-z0-9._-]{0,79})\s*" (str/trim text))
            collection (if (= kind "unit") "units" "streams")
            item (first (filter #(= id (get % "id")) (get model collection)))
            candidate (update model collection #(filterv (fn [x] (not= id (get x "id"))) %))]
        (when-not (and match item (= (second match) (if (= kind "unit") "设备" "物流"))
                       (or (= (str/upper-case (nth match 2)) (str/upper-case id))
                           (= (str/upper-case (nth match 2)) (some-> (get item "tag") str/upper-case)))
                       (contract/valid-case? candidate))
          (fail! :invalid "删除指令不明确，或对象仍被引用或不可删除"))
        {:operation "delete" :kind kind :id id :before item :after nil})

      (and (= operation "move") (= kind "unit") (= #{"operation" "kind" "id" "dx" "dy"} (set (keys raw)))
           (delta? dx) (delta? dy) (or (not (zero? dx)) (not (zero? dy))) (stated-move? text entities id dx dy))
      {:operation "move" :kind kind :id id :dx dx :dy dy}

            (and (= operation "reconnect") (= kind "stream") model
           (= #{"operation" "kind" "id" "from" "to"} (set (keys raw))))
      (let [old (first (filter #(= id (get % "id")) (get model "streams")))
            before (select-keys old ["from" "to"])
            after (select-keys raw ["from" "to"])
            candidate (update model "streams" #(mapv (fn [stream] (if (= id (get stream "id"))
                                                                       (merge stream after) stream)) %))]
        (when-not (and old (not= before after) (stated-reconnect? text entities id (get after "from") (get after "to")) (contract/valid-case? candidate))
          (fail! :invalid "重连端口不存在、方向不符、被占用或不满足案例校验"))
        {:operation "reconnect" :kind kind :id id :before before :after after})

      (and (= operation "set-tag") (= #{"operation" "kind" "id" "tag"} (set (keys raw)))
           (or (nil? (get raw "tag")) (and (valid-id? (get raw "tag")) (mentions? text (get raw "tag"))))
           (stated-tag? text entities kind id (get raw "tag"))
           (not= (get raw "tag") (get (first hits) "tag"))
           (not-any? #(and (= kind (get % "kind")) (not= id (get % "id")) (some? (get raw "tag"))
                           (= (some-> (get % "tag") str/upper-case) (some-> (get raw "tag") str/upper-case))) entities))
      {:operation "set-tag" :kind kind :id id :before (get (first hits) "tag") :after (get raw "tag")}

      (and (= operation "move-junction") (= kind "junction") model (= #{"operation" "kind" "id"} (set (keys raw))))
      (let [{:keys [target dx dy]} (stated-junction-move text)
            needle (some-> target str/upper-case)
            matches (when needle (filter (fn [entity]
                                           (and (= "junction" (get entity "kind"))
                                                (some (fn [v] (and (string? v) (= needle (str/upper-case v))))
                                                      [(get entity "id") (get entity "name")]))) entities))]
        (when-not (and (= 1 (count matches)) (= id (get (first matches) "id")))
          (fail! :invalid "连接点、方向或距离不明确，请指定唯一名称或 ID 及数值距离"))
        {:operation "move-junction" :kind kind :id id :dx dx :dy dy})

      (and (= operation "move-boundary") (= kind "stream") model (= #{"operation" "kind" "id" "side"} (set (keys raw))))
      (let [{:keys [target side dx dy]} (stated-boundary-move text)
            stream (first (filter #(= id (get % "id")) (get model "streams")))
            needle (some-> target str/trim str/upper-case)
            matches (when needle (filter #(and (= "stream" (get % "kind"))
                                               (some (fn [v] (and (string? v) (= needle (str/upper-case v))))
                                                     [(get % "id") (get % "tag") (get % "name")])) entities))]
        (when-not (and target stream (= 1 (count matches)) (= id (get (first matches) "id"))
                       (= side (get raw "side"))
                       (nil? (get stream (if (= side "in") "from" "to"))))
          (fail! :invalid "图外连接符、方向或距离不明确；请指定已有的输入或输出端及数值距离"))
        {:operation "move-boundary" :kind "stream" :id id :side side :dx dx :dy dy})

      (and (= operation "route-vertices") (= kind "stream") model (= #{"operation" "kind" "id"} (set (keys raw))))
      (let [{:keys [target vertices]} (stated-route text)
            matches (when target (filter #(and (= "stream" (get % "kind"))
                                                (some (fn [v] (and (string? v) (= (str/upper-case target) (str/upper-case v))))
                                                      [(get % "id") (get % "tag")])) entities))]
        (when-not (and (= 1 (count matches)) (= id (get (first matches) "id")) (seq vertices))
          (fail! :invalid "物流或折点坐标不明确，请明确指定物流位号和坐标"))
        {:operation "route-vertices" :kind kind :id id :after vertices})

      (and (= operation "route-reset") (= kind "stream") model (= #{"operation" "kind" "id"} (set (keys raw))))
      (let [match (or (re-matches #"(?i)(?:请\s*)?(?:把|将)?\s*物流\s*(.+?)\s*的\s*(?:路线|走线|折点)\s*(?:恢复(?:为)?|改为|重置为)\s*自动(?:走线|布线)\s*[。！!]?" (str/trim text))
                      (re-matches #"(?i)(?:请\s*)?(?:把|将)?\s*物流\s*([A-Za-z0-9][A-Za-z0-9._-]{0,79})\s*(?:的)?\s*(?:路线|走线|折点)?\s*(?:恢复(?:为)?|改为|重置为)\s*自动(?:走线|布线)\s*[。！!]?" (str/trim text)))
            target (some-> match second str/trim)
            matches (when target (filter #(and (= "stream" (get % "kind"))
                                                (some (fn [v] (and (string? v) (= (str/upper-case target) (str/upper-case v))))
                                                      [(get % "id") (get % "tag") (get % "name")])) entities))]
        (when-not (and (= 1 (count matches)) (= id (get (first matches) "id")))
          (fail! :invalid "物流不明确，请使用唯一名称、ID 或位号"))
        {:operation "route-reset" :kind kind :id id :after nil})

      (and (= operation "label-offset") (= kind "stream") (= #{"operation" "kind" "id" "offset"} (set (keys raw)))
           (delta? (get raw "offset")) (<= -1000 (get raw "offset") 1000) (stated-offset? text entities id (get raw "offset")))
      {:operation "label-offset" :kind kind :id id :offset (get raw "offset")}

      :else (fail! :invalid "模型返回的提案不符合允许的操作，或指令未明确给出所需信息"))))

(defn propose
  "返回经验证的提案；不修改、保存或审批任何图纸。"
  ([request] (propose nil request))
  ([db request]
  (api/execute
   #(let [raw (api/body-json request) body (dissoc raw "session_id" "include_images") _ (validate-input! body)
          config (or (configuration) (fail! :unavailable "尚未配置模型服务"))
          context (cond-> (model-context body)
                    (get raw "session_id") (merge (session-context db (get raw "session_id") (true? (get raw "include_images")))))
          content (request-model config context)]
      (api/json-response 200 {:proposal (normalize-result! content (get context "entities") (get body "case") (get body "text"))})))))

(defn discuss-materials [db request]
  (api/execute
   #(let [body (api/body-json request) question (get body "text") session (get-in request [:path-params :session])
          _ (when-not (and (string? question) (<= 1 (count question) 300)) (fail! :invalid "请输入资料问题。"))
          config (or (configuration) (fail! :unavailable "尚未配置模型服务"))
          input (assoc (session-context db session (true? (get body "include_images"))) "reference_question" question)
          answer (get (try (json/read-str (request-model config input))
                           (catch java.io.IOException _ nil)
                           (catch java.lang.RuntimeException e (if (ex-data e) (throw e) nil))) "answer")]
      (when-not (and (string? answer) (not (str/blank? answer)) (<= (count answer) 12000))
        (fail! :invalid "模型没有返回可用的资料答复。"))
      (api/json-response 200 {:answer answer}))))

(defn classify-edits [request]
  (api/execute
    #(let [body (api/body-json request) clauses (get body "clauses")]
       (when-not (and (= #{"clauses"} (set (keys body))) (vector? clauses) (<= 1 (count clauses) 10)
                      (every? (fn [s] (and (string? s) (<= 1 (count (str/trim s)) 300))) clauses)
                      (<= (reduce + (map count clauses)) 300))
         (fail! :invalid "请用 300 字以内描述要修改的对象和动作。"))
       (let [config (or (configuration) (fail! :unavailable "模型未连接。"))
             content (request-model config {"clauses" clauses})
             response (try (json/read-str content) (catch Exception _ nil))
             actions (get response "actions")]
         (api/json-response 200
           {:actions (if (and (map? response) (= #{"actions"} (set (keys response)))
                              (vector? actions) (= (count clauses) (count actions))
                              (every? #{"rename" "symbol" "valve" "bind" "unknown"} actions))
                       actions
                       (vec (repeat (count clauses) "unknown")))})))))
