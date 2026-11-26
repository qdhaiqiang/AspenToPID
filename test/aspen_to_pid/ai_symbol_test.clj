(ns aspen-to-pid.ai-symbol-test
  "验证 AI 补缺图例只返回经严格校验、可入库、不编造类型的未保存提案。"
  (:require [aspen-to-pid.ai-symbol :as sym]
            [aspen-to-pid.ai-proposal :as ai]
            [aspen-to-pid.contract :as contract]
            [clojure.data.json :as json]
            [clojure.test :refer [deftest is testing]]))

(defn- request [payload]
  {:headers {"content-type" "application/json"}
   :body (java.io.ByteArrayInputStream. (.getBytes (json/write-str payload) "UTF-8"))})

(defn- call [payload output]
  (with-redefs [ai/configuration (constantly {:model "test-model"})
                ai/request-model (fn [_ _] (if (string? output) output (json/write-str output)))]
    (sym/propose (request payload))))

(defn- body [resp] (json/read-str (:body resp)))

(deftest path-validator-accepts-clean-geometry
  (is (true? (sym/valid-symbol-path? "M 10 37 L 134 37")))
  (is (true? (sym/valid-symbol-path? "M 20 10 L 124 10 L 124 64 L 20 64 Z")))
  (is (true? (sym/valid-symbol-path? "M 72 10 C 40 10 40 64 72 64"))))

(deftest path-validator-rejects-unsafe-or-meaningless-geometry
  (testing "注入字符、脚本、越界坐标、无绘制命令、超长都被拒"
    (is (false? (sym/valid-symbol-path? "M 10 10 L 20 20 <script>")))
    (is (false? (sym/valid-symbol-path? "M 10 10 L 99999 20")))
    (is (false? (sym/valid-symbol-path? "M 10 10 L -999 20")))
    (is (false? (sym/valid-symbol-path? "M 10 10")))
    (is (false? (sym/valid-symbol-path? "Z")))
    (is (false? (sym/valid-symbol-path? "")))
    (is (false? (sym/valid-symbol-path? (str "M 0 0 " (apply str (repeat 700 "L 1 1 ")))))))
  (testing "非字符串或非有限数被拒"
    (is (false? (sym/valid-symbol-path? nil)))
    (is (false? (sym/valid-symbol-path? "M 0 0 L 1e400 1")))))

(deftest invalid-input-never-reaches-model
  (let [sent (atom 0)]
    (with-redefs [ai/configuration (constantly {:model "test-model"})
                  ai/request-model (fn [_ _] (swap! sent inc) "{}")]
      (doseq [bad [{} {"items" []} {"items" [{"kind" "filter"}]}
                    {"items" [{"kind" "bad kind!" "name" "x"}]}
                    {"items" [{"kind" "filter" "name" ""}]}
                    {"items" [{"kind" "filter" "name" "过滤器"} {"kind" "filter" "name" "重复"}]}
                    {"items" (vec (repeat 21 {"kind" "a" "name" "b"}))}
                    {"items" [{"kind" "filter" "name" "过滤器"}] "extra" 1}]]
        (is (= 422 (:status (sym/propose (request bad))))))
      (is (zero? @sent)))))

(deftest missing-config-reports-unavailable
  (with-redefs [ai/configuration (constantly nil)]
    (is (= 503 (:status (sym/propose (request {"items" [{"kind" "filter" "name" "过滤器"}]})))))))

(deftest valid-generation-returns-storable-proposal
  (let [resp (call {"items" [{"kind" "filter" "name" "过滤器"}]}
                   {"symbols" [{"kind" "filter" "paths" ["M 20 10 L 124 10 L 124 64 L 20 64 Z" "M 40 10 L 40 64"]}]})
        symbols (get (body resp) "symbols")
        one (first symbols)]
    (is (= 200 (:status resp)))
    (is (= "filter" (get one "kind")))
    (is (= "path" (get one "shape")))
    (is (= "M 20 10 L 124 10 L 124 64 L 20 64 Z M 40 10 L 40 64" (get one "path")))
    (is (re-find #"AI 生成" (get one "source")))
    (is (re-find #"test-model" (get one "source")))
    (is (re-find #"待工程核对" (get one "source")))
    (testing "返回的几何可通过图例入库契约"
      (let [base-symbols (mapv (fn [[id kind]] {"id" id "kind" kind "name" kind "shape" "rect" "color" "#ffffff" "source" "测试"})
                               [["t" "distillation-column"] ["h" "heat-exchanger"] ["p" "pump"] ["v" "vessel"] ["o" "other"]])
            base-mapping {"distillation-column" "t" "heat-exchanger" "h" "pump" "p" "vessel" "v" "other" "o"}
            library {"symbols" (conj base-symbols {"id" "s1" "kind" "filter" "name" "过滤器" "shape" "path"
                                                   "color" "#ffffff" "source" (get one "source") "path" (get one "path")})
                     "mapping" (assoc base-mapping "filter" "s1")
                     "equipment_types" [{"id" "filter" "label" "过滤器"}]}]
        (is (nil? (contract/validate-snapshot "library" library)))))))

(deftest unsafe-generation-is-flagged-not-fabricated
  (let [resp (call {"items" [{"kind" "filter" "name" "过滤器"} {"kind" "mixer" "name" "混合器"}]}
                   {"symbols" [{"kind" "filter" "paths" ["M 0 0 L 99999 0"]}
                               {"kind" "mixer" "paths" ["M 10 10 L 100 10"]}
                               {"kind" "ghost" "paths" ["M 0 0 L 1 1"]}]})
        symbols (get (body resp) "symbols")]
    (is (= 2 (count symbols)) "只返回输入中的类型，忽略模型编造的类型")
    (is (= "filter" (get (first symbols) "kind")))
    (is (contains? (first symbols) "error") "越界坐标被判无效，不生成图形")
    (is (nil? (get (first symbols) "path")))
    (is (= "M 10 10 L 100 10" (get (second symbols) "path")))))

(deftest malformed-model-response-is-unavailable
  (is (= 503 (:status (call {"items" [{"kind" "filter" "name" "过滤器"}]} "not json"))))
  (is (= 503 (:status (call {"items" [{"kind" "filter" "name" "过滤器"}]} {"nope" 1})))))
