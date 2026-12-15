(ns aspen-to-pid.ai-proposal-test
  "验证模型响应只能成为白名单内、基于当前对象的名称提案。"
  (:require [aspen-to-pid.ai-proposal :as ai]
            [aspen-to-pid.contract :as contract]
            [clojure.data.json :as json]
            [clojure.test :refer [deftest is]]))

(defn- request [payload]
  {:headers {"content-type" "application/json"}
   :body (java.io.ByteArrayInputStream. (.getBytes (json/write-str payload) "UTF-8"))})

(deftest unsupported-models-never-reach-model-provider
  (let [model (json/read-str (slurp "fixtures/synthetic/fine-methanol-water.json"))
        sent (atom 0)]
    (with-redefs [contract/valid-case? (constantly true)
                  ai/configuration (constantly {:model "test"})
                  ai/request-model (fn [_ _] (swap! sent inc) "{}")]
      (doseq [bad [(assoc model "schema_version" "0.3.0" "junctions" [{"id" "bad" "ports" []}])
                   (assoc model "schema_version" "0.2.0" "junctions" [])
                   (assoc-in model ["streams" 0 "to"] {"junction_id" "j" "port_id" "p"})
                   (assoc model "schema_version" "9.0.0")]]
        (is (= 422 (:status (ai/propose (request {"text" "新增设备" "case" bad}))))))
      (is (zero? @sent)))))

(deftest branch-model-allows-verified-geometry-and-name-proposals
  (let [base (json/read-str (slurp "fixtures/synthetic/fine-methanol-water.json"))
        junction {"id" "j1" "name" "连接点" "source" {"origin" "unknown" "source_reference" nil}
                  "ports" [{"id" "in" "direction" "in"} {"id" "out" "direction" "out"}]}
        model (assoc base "schema_version" "0.3.0" "junctions" [junction])
        calls (atom [])
        call (fn [text output]
               (with-redefs [ai/configuration (constantly {:model "test"})
                             ai/request-model (fn [_ input] (swap! calls conj input) (json/write-str output))]
                 (ai/propose (request {"text" text "case" model}))))]
    (is (= 200 (:status (call "把设备 column-01 向右移动 50"
                              {"operation" "move" "kind" "unit" "id" "column-01" "dx" 50 "dy" 0}))))
    (is (= 200 (:status (call "把设备 column-01 的名称改为 测试塔"
                              {"operation" "rename" "kind" "unit" "id" "column-01" "name" "测试塔"}))))
    (is (= 422 (:status (call "不要把设备 column-01 的名称改为 测试塔"
                              {"operation" "rename" "kind" "unit" "id" "column-01" "name" "测试塔"}))))
    (is (= 422 (:status (call "把设备 column-01 的名称改为 测试塔"
                              {"operation" "rename" "kind" "unit" "id" "column-01" "name" "虚构塔"}))))
    (is (= 422 (:status (call "把设备 column-01 的名称改为 测试塔"
                              {"operation" "rename" "kind" "unit" "id" "reboiler-01" "name" "测试塔"}))))
    (is (= 200 (:status (call "把物流 feed 位号改为 M-333"
                              {"operation" "set-tag" "kind" "stream" "id" "feed" "tag" "M-333"}))))
    (is (= 422 (:status (call "不要把物流 feed 位号改为 M-333"
                              {"operation" "set-tag" "kind" "stream" "id" "feed" "tag" "M-333"}))))
    (is (= 422 (:status (call "把物流 feed 位号改为 M-333"
                              {"operation" "set-tag" "kind" "stream" "id" "feed" "tag" "M-334"}))))
    (is (= 422 (:status (call "把设备 column-01 向右移动 50"
                              {"operation" "move" "kind" "unit" "id" "column-01" "dx" 51 "dy" 0}))))
    (is (every? #(not (contains? % "case")) @calls))
    (is (every? #(not (contains? % "simulation")) @calls))))

(deftest model-junction-move-requires-explicit-unambiguous-input
(let [base (json/read-str (slurp "fixtures/synthetic/fine-methanol-water.json"))
 junction {"id" "j1" "name" "分流点" "source" {"origin" "unknown" "source_reference" nil} "ports" [{"id" "in" "direction" "in"} {"id" "out" "direction" "out"}]}
 model (assoc base "schema_version" "0.3.0" "junctions" [junction]) calls (atom [])
 output {"operation" "move-junction" "kind" "junction" "id" "j1"}
 call (fn [model text output] (with-redefs [ai/configuration (constantly {:model "test"}) ai/request-model (fn [_ input] (swap! calls conj input) (json/write-str output))] (ai/propose (request {"text" text "case" model}))))]
(let [response (call model "请把连接点 分流点 往右移 50。" output) result (json/read-str (:body response))] (is (= 200 (:status response))) (is (= {"operation" "move-junction" "kind" "junction" "id" "j1" "dx" 50.0 "dy" 0} (get result "proposal"))))
(is (= 200 (:status (call model "请把连接点 分流点 往右挪 50 个画布单位。" output))))
(is (= 422 (:status (call model "不要把连接点 分流点 往右移 50" output))))
(is (= 422 (:status (call model "把连接点 分流点 往右移 0" output))))
(is (= 422 (:status (call model "把连接点 分流点 往右移 10001" output))))
(is (= 422 (:status (call model "把连接点 分流点 往右移 50" (assoc output "id" "j2")))))
(is (= 422 (:status (call model "把连接点 分流点 往右移 50" (assoc output "dx" 500)))))
(is (= 422 (:status (call (update model "junctions" conj (assoc junction "id" "j2")) "把连接点 分流点 往右移 50" output))))
(is (some #(and (= "junction" (get % "kind")) (= "j1" (get % "id"))) (get (first @calls) "entities")))
(is (every? #(and (not (contains? % "case")) (not (contains? % "simulation")) (not (re-find #"mass_flow_kg_h|source_reference" (json/write-str %)))) @calls))
)
)

(deftest reconnect-proposal-validates-topology-and-minimizes-context
  (let [model (-> (json/read-str (slurp "fixtures/synthetic/fine-methanol-water.json"))
                  (assoc-in ["provenance" "origin"] "manual")
                  (assoc-in ["simulation" "run_status"] "unknown")
                  (update-in ["units" 2 "ports"] conj {"id" "reserve" "direction" "in"}))
        input {"text" "将 FEED 从界外改接 pump-01/reserve" "case" model}
        config {:endpoint "http://localhost:9999/v1/chat/completions" :host "localhost" :model "test"}]
    (with-redefs [ai/configuration (fn [] config)
                  ai/request-model (fn [_ context]
                                     (is (not (contains? context "case")))
                                     (is (contains? context "topology"))
                                     (is (not (re-find #"mass_flow_kg_h" (json/write-str context))))
                                     "{\"operation\":\"reconnect\",\"kind\":\"stream\",\"id\":\"feed\",\"from\":null,\"to\":{\"unit_id\":\"pump-01\",\"port_id\":\"reserve\"}}")]
      (let [result (ai/propose (request input)) report (json/read-str (:body result))]
        (is (= 200 (:status result)))
        (is (= "reconnect" (get-in report ["proposal" "operation"])))
        (is (= "reserve" (get-in report ["proposal" "after" "to" "port_id"])))))
    (with-redefs [ai/configuration (fn [] config)
                  ai/request-model (fn [_ _] "{\"operation\":\"reconnect\",\"kind\":\"stream\",\"id\":\"feed\",\"from\":null,\"to\":{\"unit_id\":\"exchanger-01\",\"port_id\":\"in\"}}")]
      (is (= 422 (:status (ai/propose (request input))))))))

(deftest model-boundary-move-uses-explicit-original-direction-and-distance
  (let [model (json/read-str (slurp "fixtures/synthetic/fine-methanol-water.json"))
        response {"operation" "move-boundary" "kind" "stream" "id" "feed" "side" "in"}
        call (fn [m text output]
               (with-redefs [ai/configuration (constantly {:model "test"})
                             ai/request-model (fn [_ _] (json/write-str output))]
                 (ai/propose (request {"text" text "case" m}))))
        text "把物流 feed 的输入连接符向右移动 50"
        result (call model text response)]
    (is (= 200 (:status result)))
    (is (= {"operation" "move-boundary" "kind" "stream" "id" "feed" "side" "in" "dx" 50.0 "dy" 0}
           (get (json/read-str (:body result)) "proposal")))
    (doseq [bad ["不要把物流 feed 的输入连接符向右移动 50" "把物流 feed 的输入连接符向右移动"
                 "把物流 feed 的输入连接符向右移动 0" "把物流 feed 的输入连接符向右移动 10001"
                 "把物流 feed 的输出连接符向右移动 50"]]
      (is (= 422 (:status (call model bad response)))))
    (is (= 200 (:status (call model "请把物流 进料 的输入连接符往右移 50。" response))))
    (is (= 200 (:status (call model "请把物流 进料 的输入连接符往右挪 50 个画布单位。" response))))
    (is (= 422 (:status (call model "不要把物流 进料 的输入连接符往右移 50。" response))))
    (is (= 422 (:status (call (assoc-in model ["streams" 1 "name"] "进料")
                             "把物流 进料 的输入连接符向右移动 50" response))))
    (is (= 422 (:status (call model "把物流 进料 的输入连接符向右移动 50" (assoc response "id" "bottoms")))))
    (is (= 422 (:status (call model text (assoc response "side" "out")))))
    (is (= 422 (:status (call model text (assoc response "id" "bottoms")))))
    (is (= 422 (:status (call model text (assoc response "dx" 999)))))
    (is (= 422 (:status (call (assoc-in model ["streams" 1 "tag"] "feed") text response))))
    (let [out-text "把物流 bottoms 的输出边界向上移动 12.5"
          out (call model out-text (assoc response "id" "bottoms" "side" "out"))]
      (is (= 200 (:status out)))
      (is (= -12.5 (get-in (json/read-str (:body out)) ["proposal" "dy"]))))))

(deftest model-route-requires-explicit-unambiguous-vertices
  (let [model (json/read-str (slurp "fixtures/synthetic/fine-methanol-water.json"))
        response {"operation" "route-vertices" "kind" "stream" "id" "feed"}
        call (fn [m text output]
               (with-redefs [ai/configuration (constantly {:model "test"})
                             ai/request-model (fn [_ _] (json/write-str output))]
                 (ai/propose (request {"text" text "case" m}))))
        text "把物流 feed 的折点设为 300,400；500,400"
        result (call model text response)]
    (is (= 200 (:status result)))
    (is (= [{"x" 300.0 "y" 400.0} {"x" 500.0 "y" 400.0}]
           (get-in (json/read-str (:body result)) ["proposal" "after"])))
    (is (= 422 (:status (call model "把物流 feed 的折点设为合适的位置" response))))
    (is (= 422 (:status (call model "把物流 feed 的折点设为 1000001,2" response))))
    (is (= 422 (:status (call model "不要把物流 feed 的折点设为 300,400" response))))
    (is (= 422 (:status (call model (str "把物流 feed 的折点设为 " (apply str (interpose ";" (repeat 21 "1,2")))) response))))
    (is (= 422 (:status (call model text (assoc response "vertices" [{"x" 3 "y" 4}])))))
    (is (= 422 (:status (call model text (assoc response "id" "distillate")))))
    (let [ambiguous (assoc-in model ["streams" 1 "tag"] "feed")]
      (is (= 422 (:status (call ambiguous text response)))))))

(deftest model-route-reset-requires-explicit-unique-target
  (let [model (json/read-str (slurp "fixtures/synthetic/fine-methanol-water.json"))
        response {"operation" "route-reset" "kind" "stream" "id" "feed"}
        call (fn [m text output]
               (with-redefs [ai/configuration (constantly {:model "test"})
                             ai/request-model (fn [_ _] (json/write-str output))]
                 (ai/propose (request {"text" text "case" m}))))
        text "把物流 feed 的路线恢复为自动走线"]
    (is (= 200 (:status (call model text response))))
    (is (= 200 (:status (call model "请把物流 进料 的路线恢复为自动走线。" response))))
    (is (= 422 (:status (call model "请不要把物流 进料 的路线恢复为自动走线。" response))))
    (is (= 422 (:status (call (assoc-in model ["streams" 1 "name"] "进料") "把物流 进料 的路线恢复自动走线" response))))
    (is (= 422 (:status (call model "不要把物流 feed 恢复自动走线" response))))
    (is (= 422 (:status (call model text (assoc response "id" "distillate")))))
    (is (= 422 (:status (call model text (assoc response "vertices" [])))))
    (is (= 422 (:status (call (assoc-in model ["streams" 1 "tag"] "feed") text response))))))

(deftest reconnect-refuses-unbalanced-synthetic-case
  (let [model (-> (json/read-str (slurp "fixtures/synthetic/fine-methanol-water.json"))
                  (update-in ["units" 2 "ports"] conj {"id" "reserve" "direction" "in"}))
        input {"text" "重连" "case" model}]
    (with-redefs [ai/configuration (fn [] {:model "test"})
                  ai/request-model (fn [_ _] "{\"operation\":\"reconnect\",\"kind\":\"stream\",\"id\":\"feed\",\"from\":null,\"to\":{\"unit_id\":\"pump-01\",\"port_id\":\"reserve\"}}")]
      (is (= 422 (:status (ai/propose (request input))))))))

(deftest model-output-is-untrusted
  (let [input {"text" "把 T-101 名称改为 新塔" "entities" [{"kind" "unit" "id" "column-01" "tag" "T-101" "name" "塔"}]}
        config {:endpoint "http://localhost:9999/v1/chat/completions" :host "localhost" :model "test" :api-key "secret"}]
    (with-redefs [ai/configuration (fn [] config)
                  ai/request-model (fn [_ body]
                                     (is (= input body))
                                     "{\"operation\":\"rename\",\"kind\":\"unit\",\"id\":\"column-01\",\"name\":\"新塔\"}")]
      (let [status (json/read-str (:body (ai/status {})))
            result (ai/propose (request input))
            proposal (get (json/read-str (:body result)) "proposal")]
        (is (= 200 (:status result)))
        (is (= "塔" (get proposal "before")))
        (is (= "新塔" (get proposal "after")))
        (is (not (contains? status "api-key")))
        (is (= 3 (get status "proposal_validation_version")))))
    (with-redefs [ai/configuration (fn [] config)
                  ai/request-model (fn [_ _] "{\"operation\":\"move\",\"kind\":\"unit\",\"id\":\"column-01\",\"dx\":50,\"dy\":0}")]
      (do
        (is (= 422 (:status (ai/propose (request input)))))
        (let [move-input (assoc input "text" "把 T-101 向右移动 50")
              result (json/read-str (:body (ai/propose (request move-input))))]
          (is (= "move" (get-in result ["proposal" "operation"])))
          (is (= 50 (get-in result ["proposal" "dx"]))))))
    (doseq [bad ["{\"operation\":\"delete\",\"kind\":\"unit\",\"id\":\"column-01\",\"name\":\"新塔\"}"
                 "{\"operation\":\"rename\",\"kind\":\"unit\",\"id\":\"missing\",\"name\":\"新塔\"}"
                 "{\"operation\":\"rename\",\"kind\":\"unit\",\"id\":\"column-01\",\"name\":\"新塔\",\"command\":\"run\"}"
                 "not json"]]
      (with-redefs [ai/configuration (fn [] config) ai/request-model (fn [_ _] bad)]
        (is (= 422 (:status (ai/propose (request input)))))))
    (with-redefs [ai/configuration (constantly nil)]
      (is (= 503 (:status (ai/propose (request input))))))))

(deftest model-tag-offset-and-reconnect-require-exact-affirmative-instructions
  (let [entities [{"kind" "unit" "id" "column-01" "tag" "T-101" "name" "塔"}
                  {"kind" "unit" "id" "column-02" "tag" "T-1010" "name" "备用塔"}
                  {"kind" "stream" "id" "feed" "tag" "S-101" "name" "原料"}
                  {"kind" "stream" "id" "feed-2" "tag" "S-1010" "name" "备用原料"}]
        call (fn [text output]
               (with-redefs [ai/configuration (fn [] {:model "test"})
                             ai/request-model (fn [_ _] (json/write-str output))]
                 (ai/propose (request {"text" text "entities" entities}))))
        tag {"operation" "set-tag" "kind" "unit" "id" "column-01" "tag" "T-102"}
        offset {"operation" "label-offset" "kind" "stream" "id" "feed" "offset" 30}]
    (is (= 200 (:status (call "把 T-101 位号改为 T-102" tag))))
    (let [ambiguous (assoc-in entities [2 "tag"] "T-101")
          invoke (fn [text] (with-redefs [ai/configuration (fn [] {:model "test"})
                                          ai/request-model (fn [_ _] (json/write-str tag))]
                              (ai/propose (request {"text" text "entities" ambiguous}))))]
      (is (= 422 (:status (invoke "把 T-101 位号改为 T-102"))))
      (is (= 200 (:status (invoke "把设备 T-101 位号改为 T-102")))))
    (doseq [text ["不要把 T-101 位号改为 T-102" "把 T-1010 位号改为 T-102" "把 T-101 位号改为 T-1020"]]
      (is (= 422 (:status (call text tag)))))
    (is (= 200 (:status (call "把设备 T-101 位号设为 待定" (assoc tag "tag" nil)))))
    (is (= 200 (:status (call "把 S-101 标注偏移设为 30" offset))))
    (doseq [text ["不要把 S-101 标注偏移设为 30" "把 S-1010 标注偏移设为 30" "把 S-101 标注偏移设为 300"]]
      (is (= 422 (:status (call text offset)))))
    (let [model (-> (json/read-str (slurp "fixtures/synthetic/fine-methanol-water.json"))
                    (assoc-in ["provenance" "origin"] "manual")
                    (assoc-in ["simulation" "run_status"] "unknown")
                    (update-in ["units" 2 "ports"] conj {"id" "reserve" "direction" "in"}))
          response {"operation" "reconnect" "kind" "stream" "id" "feed" "from" nil
                    "to" {"unit_id" "pump-01" "port_id" "reserve"}}
          reconnect (fn [text output]
                      (with-redefs [ai/configuration (fn [] {:model "test"})
                                    ai/request-model (fn [_ _] (json/write-str output))]
                        (ai/propose (request {"text" text "case" model}))))]
      (is (= 200 (:status (reconnect "将 FEED 从界外改接 pump-01/reserve" response))))
      (doseq [text ["不要将 FEED 从界外改接 pump-01/reserve"
                    "将 FEED2 从界外改接 pump-01/reserve"
                    "将 FEED 从界外改接 pump-01/reserve2"]]
        (is (= 422 (:status (reconnect text response))))))))

(deftest model-rename-requires-exact-target-and-affirmative-command
  (let [entities [{"kind" "unit" "id" "column-01" "tag" "T-101" "name" "精馏塔"}
                  {"kind" "unit" "id" "column-02" "tag" "T-1010" "name" "备用塔"}]
        proposal {"operation" "rename" "kind" "unit" "id" "column-01" "name" "新塔"}
        call (fn [text items output]
               (with-redefs [ai/configuration (fn [] {:model "test"})
                             ai/request-model (fn [_ _] (json/write-str output))]
                 (ai/propose (request {"text" text "entities" items}))))]
    (is (= 200 (:status (call "把设备精馏塔的名称改为 新塔" entities proposal))))
    (is (= 200 (:status (call "把 T-101 名称改为 新塔" entities proposal))))
    (let [ambiguous (conj entities {"kind" "stream" "id" "feed" "tag" "T-101" "name" "进料"})]
      (is (= 422 (:status (call "把 T-101 名称改为 新塔" ambiguous proposal))))
      (is (= 200 (:status (call "把设备 T-101 名称改为 新塔" ambiguous proposal)))))
    (doseq [text ["不要把 T-101 名称改为 新塔" "把 T-1010 名称改为 新塔"
                  "把备用塔名称改为 新塔" "把 T-101 名称改为 新塔备用"]]
      (is (= 422 (:status (call text entities proposal)))))
    (is (= 422 (:status (call "把精馏塔名称改为 新塔" (assoc-in entities [1 "name"] "精馏塔") proposal))))))

(deftest model-move-resolves-exact-unique-name
  (let [entities [{"kind" "unit" "id" "column-01" "tag" "T-101" "name" "精馏塔"}
                  {"kind" "unit" "id" "column-02" "tag" "T-1010" "name" "备用塔"}]
        proposal {"operation" "move" "kind" "unit" "id" "column-01" "dx" 50 "dy" 0}
        call (fn [text items output]
               (with-redefs [ai/configuration (fn [] {:model "test"})
                             ai/request-model (fn [_ _] (json/write-str output))]
                 (ai/propose (request {"text" text "entities" items}))))]
    (doseq [text ["把精馏塔向右移动 50" "请把设备 T-101 向右移动 50 像素。" "请把设备 T-101 往右移 50。" "请把设备 T-101 往右挪 50 个画布单位。" "把精馏塔向右挪动 50 个像素"]]
      (is (= 200 (:status (call text entities proposal)))))
    (is (= 422 (:status (call "请不要把设备 T-101 往右移 50。" entities proposal))))
    (is (= 422 (:status (call "不要把设备 T-101 往右挪 50 个画布单位" entities proposal))))
    (is (= 422 (:status (call "把设备 T-101 往右挪 50 毫米" entities proposal))))
    (is (= 422 (:status (call "请把设备 T-101 往左移 50。" entities proposal))))
    (is (= 422 (:status (call "把备用塔向右移动 50" entities proposal))))
    (is (= 422 (:status (call "把 T-1010 向右移动 50" entities proposal))))
    (is (= 422 (:status (call "把精馏塔向左移动 50" entities proposal))))
    (is (= 422 (:status (call "把精馏塔向右移动 51" entities proposal))))
    (is (= 422 (:status (call "把精馏塔向右移动 50" (assoc-in entities [1 "name"] "精馏塔") proposal))))
    (is (= 200 (:status (call "把备用塔向上平移 12.5 px" entities
                              (assoc proposal "id" "column-02" "dx" 0 "dy" -12.5)))))))

(deftest explicit-values-and-endpoint-direction-are-required
  (let [entities [{"kind" "unit" "id" "column-01" "tag" "T-101" "name" "塔"}
                  {"kind" "stream" "id" "feed" "tag" "S-101" "name" "原料"}]
        call (fn [text output]
               (with-redefs [ai/configuration (fn [] {:model "test"})
                             ai/request-model (fn [_ _] (json/write-str output))]
                 (ai/propose (request {"text" text "entities" entities}))))]
    (is (= 422 (:status (call "把 T-101 名称改为 精馏塔" {"operation" "rename" "kind" "unit" "id" "column-01" "name" "虚构名称"}))))
    (is (= 200 (:status (call "把 T-101 位号改为 T-102" {"operation" "set-tag" "kind" "unit" "id" "column-01" "tag" "T-102"}))))
    (is (= 422 (:status (call "把 T-101 位号改为 T-102" {"operation" "set-tag" "kind" "unit" "id" "column-01" "tag" "T-103"}))))
    (is (= 200 (:status (call "把 S-101 标注偏移设为 30" {"operation" "label-offset" "kind" "stream" "id" "feed" "offset" 30}))))
    (is (= 422 (:status (call "把 S-101 标注偏移设为 30" {"operation" "label-offset" "kind" "stream" "id" "feed" "offset" 40}))))))


(deftest model-delete-requires-explicit-target-and-preserves-topology
  (let [model (update (json/read-str (slurp "fixtures/synthetic/fine-methanol-water.json")) "units" conj
                      {"id" "spare" "name" "备用设备" "type" "other" "ports" [{"id" "in" "direction" "in"}]})
        call (fn [text id]
               (with-redefs [ai/configuration (fn [] {:model "test"})
                             ai/request-model (fn [_ _] (json/write-str {"operation" "delete" "kind" "unit" "id" id}))]
                 (ai/propose (request {"text" text "case" model}))))]
    (is (= 200 (:status (call "删除设备 spare" "spare"))))
    (is (= 422 (:status (call "不要删除设备 spare" "spare"))))
    (is (= 422 (:status (call "删除设备 column-01" "column-01"))))))


(deftest model-add-only-accepts-explicit-attributes
  (let [model (json/read-str (slurp "fixtures/synthetic/fine-methanol-water.json"))
        call (fn [text kind id]
               (with-redefs [ai/configuration (fn [] {:model "test"})
                             ai/request-model (fn [_ _] (json/write-str {"operation" "add" "kind" kind "id" id}))]
                 (ai/propose (request {"text" text "case" model}))))]
    (is (= 200 (:status (call "新增设备 extra-1 名称 备用设备 类型 other 入口 in 左 出口 out 右" "unit" "extra-1"))))
    (is (= 422 (:status (call "新增设备 extra-1 名称 备用设备 类型 other" "unit" "extra-1"))))
    (is (= 422 (:status (call "新增设备 extra-1 名称 备用设备 类型 other 入口 in 左 出口 out 右" "unit" "other-id"))))))


(deftest relative-placement-resolves-unique-names-and-rejects-hallucinations
  (let [model (json/read-str (slurp "fixtures/synthetic/continuous-methanol-water-demo.json"))
        call (fn [model output]
               (with-redefs [ai/configuration (fn [] {:model "test"})
                             ai/request-model (fn [_ _] (json/write-str output))]
                 (ai/propose (request {"text" "把冷凝器放在精馏塔上方" "case" model}))))
        response {"operation" "relative" "kind" "unit" "id" "condenser-01" "reference_id" "column-01" "direction" "above"}
        ambiguous (update model "units" conj {"id" "cooler2" "name" "备用冷凝器" "type" "other" "ports" [{"id" "in" "direction" "in"}]})]
    (is (= 200 (:status (call model response))))
    (is (= 422 (:status (call model (assoc response "direction" "below")))))
    (is (= 422 (:status (call model (assoc response "reference_id" "reboiler-01")))))
    (is (= 422 (:status (call ambiguous response))))))

(deftest near-placement-uses-explicit-unambiguous-equipment-and-history
  (let [model (json/read-str (slurp "fixtures/synthetic/continuous-methanol-water-demo.json"))
        output {"operation" "near" "kind" "unit" "id" "condenser-01" "reference_id" "column-01"}
        text "塔顶冷凝器跟精馏塔应该是紧挨着，不应该离这么远"
        history [{"role" "user" "text" "先看看图纸"} {"role" "assistant" "text" "请说明修改。"}]
        call (fn [m instruction response]
               (with-redefs [ai/configuration (fn [] {:model "test"})
                             ai/request-model (fn [_ context]
                                                (is (= history (get context "history")))
                                                (json/write-str response))]
                 (ai/propose (request {"text" instruction "case" m "history" history}))))
        ambiguous (update model "units" conj {"id" "tower2" "name" "备用精馏塔" "type" "other" "ports" [{"id" "in" "direction" "in"}]})]
    (is (= 200 (:status (call model text output))))
    (is (= 422 (:status (call model text (assoc output "reference_id" "reboiler-01")))))
    (is (= 422 (:status (call ambiguous text output))))
    (is (= 422 (:status (call model "塔顶冷凝器跟塔不要紧挨着" output))))
    (is (= 422 (:status (call model "塔顶冷凝器跟塔应该紧挨着" output))))
    (is (= 422 (:status (call model "精馏塔跟精馏塔应该紧挨着" output))))
    (is (= 422 (:status (call model "塔顶冷凝器跟精馏塔应该紧挨着，但不要移动" output))))))

(deftest edit-classifications-have-one-result-per-clause
  (let [clauses ["把 E-102 改名为全凝器" "图例换成卧式换热器"]
        classify (fn [output]
                   (with-redefs [ai/configuration (constantly {:model "test"})
                                 ai/request-model (fn [_ input]
                                                    (is (= {"clauses" clauses} input)) output)]
                     (json/read-str (:body (ai/classify-edits (request {"clauses" clauses}))))))]
    (is (= ["rename" "symbol"] (get (classify "{\"actions\":[\"rename\",\"symbol\"]}") "actions")))
    (doseq [bad ["null" "[]" "{}" "bad" "{\"actions\":[\"rename\"]}"]]
      (is (= ["unknown" "unknown"] (get (classify bad) "actions"))))
    (is (= 422 (:status (ai/classify-edits (request {"clauses" []})))))
    (is (= 422 (:status (ai/classify-edits (request {"clauses" clauses "case" {}})))))))

(deftest legacy-rename-rejects-an-operation-in-the-name
  (let [tail "全凝器，同时把图例换成卧式换热器"]
    (with-redefs [ai/configuration (constantly {:model "test"})
                  ai/request-model (constantly (json/write-str {"operation" "rename" "kind" "unit" "id" "hx" "name" tail}))]
      (is (= 422 (:status (ai/propose (request {"text" (str "把设备 E-102 名称改为" tail)
                                                "entities" [{"id" "hx" "tag" "E-102" "name" "冷凝器" "kind" "unit"}]}))))))))
