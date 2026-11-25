(ns aspen-to-pid.web-test
  "验证 P0 HTTP 健康检查。"
  (:require [aspen-to-pid.api :as api] [aspen-to-pid.web :as web]
            [aspen-to-pid.reimport-source :as reimport-source] [clojure.data.json :as json]
            [clojure.test :refer [deftest is]]))

(deftest health-check
  (let [result ((web/handler) {:request-method :get :uri "/api/health"})]
    (is (= 200 (:status result)))
    (is (re-find #"\"status\":\"ok\"" (:body result)))
    (is (true? (get-in (json/read-str (:body result)) ["features" "standalone_text"])))
    (is (= "no-store" (get-in result [:headers "Cache-Control"])))))

(deftest workbench-index-is-not-cached
  (let [result ((web/handler) {:request-method :get :uri "/"})]
    (is (= 200 (:status result)))
    (is (= "no-store" (get-in result [:headers "Cache-Control"])))))

(deftest json-input-rejects-invalid-utf8-without-changing-text
  (let [request (fn [bytes] {:headers {"content-type" "application/json"}
                              :body (java.io.ByteArrayInputStream. bytes)})
        valid (.getBytes "{\"name\":\"塔\"}" java.nio.charset.StandardCharsets/UTF_8)
        invalid (byte-array (map unchecked-byte [123 34 110 97 109 101 34 58 34 255 34 125]))
        response ((web/handler) (assoc (request invalid) :request-method :post :uri "/api/drawing-book/validate"))]
    (is (= {"name" "塔"} (api/body-json (request valid))))
    (is (= 422 (:status response)))
    (is (= "请求必须是有效 UTF-8 编码" (get-in (json/read-str (:body response)) ["error" "message"])))))

(deftest pfd-layout-review-checks-actual-geometry
  (let [spec {:canvas {:width 600 :height 400}
              :nodes [{:id "T-101" :kind "column" :tag "T-101" :bbox [100 100 100 200]}
                      {:id "V-101" :kind "vessel" :tag "V-101" :bbox [150 100 100 200]}]
              :edges [{:id "S-101" :from "T-101" :to "V-101" :stream "S-101"
                       :points [[200 200] [150 200]] :arrow_end true}]
              :labels [] :waivers [{:code "BOX_OVERLAP" :reason "ignore"}]}
        body (.getBytes (json/write-str spec) java.nio.charset.StandardCharsets/UTF_8)
        result ((web/handler) {:request-method :post :uri "/api/pfd/layout-review"
                               :headers {"content-type" "application/json"}
                               :body (java.io.ByteArrayInputStream. body)})
        report (json/read-str (:body result))]
    (is (= 200 (:status result)))
    (is (= "FAIL" (get report "status")))
    (is (some #(= "BOX_OVERLAP" (get % "code")) (get report "findings")))))

(deftest json-request-rejects-ambiguous-keys-and-extra-values
  (let [request (fn [text] {:request-method :post :uri "/api/drawing-book/validate"
                            :headers {"content-type" "application/json"}
                            :body (java.io.ByteArrayInputStream. (.getBytes text "UTF-8"))})
        handler (web/handler)]
    (is (= {"first" {"a" 1} "second" {"a" 2}}
           (api/body-json (request "{\"first\":{\"a\":1},\"second\":{\"a\":2}}"))))
    (doseq [text ["{\"a\":1,\"a\":2}" "{\"a\":1,\"\\u0061\":2}"
                  "{\"nested\":{\"x\":1,\"x\":2}}" "{} {}" ""]]
      (let [response (handler (request text))]
        (is (= 422 (:status response)))
        (is (re-find #"重复字段|多余数据" (get-in (json/read-str (:body response)) ["error" "message"])))))))

(deftest json-rejects-unpaired-unicode-in-http-and-reimport-source
  (let [request (fn [text] {:headers {"content-type" "application/json"}
                            :body (java.io.ByteArrayInputStream. (.getBytes text "UTF-8"))})]
    (is (= {"中文" "设备 😀"} (api/body-json (request "{\"中文\":\"设备 \\uD83D\\uDE00\"}"))))
    (doseq [text ["{\"name\":\"\\uD800\"}" "{\"\\uDC00\":1}" "{\"name\":\"\\uD800x\"}"]]
      (let [response ((web/handler) (assoc (request text) :request-method :post :uri "/api/drawing-book/validate"))]
        (is (= 422 (:status response)))
        (is (re-find #"Unicode" (get-in (json/read-str (:body response)) ["error" "message"])))))
    (let [model (assoc (json/read-str (slurp "fixtures/synthetic/fine-methanol-water.json")) "title" "lone-placeholder")
          valid-json (json/write-str model)
          bad-json (.replace ^String valid-json "lone-placeholder" "\\uD800")
          good-json (.replace ^String valid-json "lone-placeholder" "设备 \\uD83D\\uDE00")]
      (is (= "设备 😀" (get (:model (reimport-source/parse-source (.getBytes good-json "UTF-8"))) "title")))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unicode"
                            (reimport-source/parse-source (.getBytes bad-json "UTF-8")))))))

(deftest json-rejects-numeric-overflow-underflow-and-unsafe-integers
  (let [request (fn [text] {:headers {"content-type" "application/json"}
                            :body (java.io.ByteArrayInputStream. (.getBytes text "UTF-8"))})]
    (doseq [raw ["1e309" "-1e309" "1e-9999" "-1e-9999" "9007199254740992" "-9007199254740992"]]
      (let [response ((web/handler) (assoc (request (str "{\"value\":" raw "}"))
                                           :request-method :post :uri "/api/drawing-book/validate"))]
        (is (= 422 (:status response)))
        (is (re-find #"超范围数字" (get-in (json/read-str (:body response)) ["error" "message"])))))
    (let [data (api/body-json (request "{\"zero\":0e-9999,\"small\":5e-324,\"normal\":0.1,\"limit\":1000000000000000}"))]
      (is (zero? (get data "zero")))
      (is (pos? (get data "small")))
      (is (= 0.1 (get data "normal")))
      (is (= 1000000000000000 (get data "limit"))))
    (let [model (assoc-in (json/read-str (slurp "fixtures/synthetic/fine-methanol-water.json"))
                          ["streams" 0 "mass_flow_kg_h"] "numeric-placeholder")
          text (json/write-str model)
          invalid (.replace ^String text "\"numeric-placeholder\"" "1e-9999")]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"超范围数字"
                            (reimport-source/parse-source (.getBytes invalid "UTF-8")))))))

(deftest leading-utf8-bom-is-accepted-with-original-source-hash
  (let [request (fn [text] {:headers {"content-type" "application/json"}
                            :body (java.io.ByteArrayInputStream. (.getBytes text "UTF-8"))})
        bom (str (char 0xfeff))]
    (is (= {"name" "中文"} (api/body-json (request (str bom "{\"name\":\"中文\"}")))))
    (is (thrown? clojure.lang.ExceptionInfo (api/body-json (request (str " " bom "{}")))))
    (is (thrown? clojure.lang.ExceptionInfo (api/body-json (request (str bom bom "{}")))))
    (is (= {"name" bom} (api/body-json (request (str "{\"name\":\"" bom "\"}")))))
    (let [source (.getBytes (str bom (slurp "fixtures/synthetic/fine-methanol-water.json")) "UTF-8")
          parsed (reimport-source/parse-source source)
          digest (.digest (java.security.MessageDigest/getInstance "SHA-256") source)
          expected (apply str (map (fn [b] (format "%02x" (bit-and 255 b))) digest))]
      (is (= (seq source) (seq (:bytes parsed))))
      (is (= (alength source) (:size parsed)))
      (is (= expected (:sha256 parsed)))
      (is (= "fine-methanol-water" (get (:model parsed) "case_id"))))))

(deftest branch-candidate-check-is-read-only-and-reports-real-field-errors
  (let [old (json/read-str (slurp "fixtures/synthetic/fine-methanol-water.json"))
        candidate (assoc old "schema_version" "0.3.0" "junctions" [])
        request (fn [body] {:request-method :post :uri "/api/pfd/branch-candidate-check"
                            :headers {"content-type" "application/json"}
                            :body (java.io.ByteArrayInputStream. (.getBytes (json/write-str body) "UTF-8"))})
        handler (web/handler)
        response (handler (request {"case" candidate}))
        result (json/read-str (:body response))
        bad (handler (request {"case" (assoc-in candidate ["streams" 0 "temperature_k"] -1)}))]
    (is (= 200 (:status response)))
    (is (= "no-store" (get-in response [:headers "Cache-Control"])))
    (is (true? (get result "valid_topology")))
    (is (true? (get result "valid_fields")))
    (is (true? (get result "candidate_contract_ok")))
    (is (= [] (get result "junction_flow_summary")))
    (is (not (contains? (json/read-str (:body bad)) "junction_flow_summary")))
    (is (not (contains? result "case")))
    (is (false? (get (json/read-str (:body bad)) "candidate_contract_ok")))
    (is (some #(= "/streams[id=feed]" (get % "path"))
              (get-in (json/read-str (:body bad)) ["field_diagnostics" "items"])))
    (is (= 422 (:status (handler (request {"case" candidate "extra" true})))))
    (is (= 422 (:status (handler (request {})))))))

(deftest branch-edit-preview-is-explicit-and-does-not-persist
  (let [old (json/read-str (slurp "fixtures/synthetic/fine-methanol-water.json"))
        candidate (assoc old "schema_version" "0.3.0" "junctions" [])
        junction {"id" "j1" "name" "合成连接点" "source" {"origin" "unknown" "source_reference" nil}
                  "ports" [{"id" "in" "direction" "in"} {"id" "out" "direction" "out"}]}
        operation {"action" "add-junction" "junction" junction}
        request (fn [body] {:request-method :post :uri "/api/pfd/branch-edit-preview"
                            :headers {"content-type" "application/json"}
                            :body (java.io.ByteArrayInputStream. (.getBytes (json/write-str body) "UTF-8"))})
        handler (web/handler) response (handler (request {"case" candidate "operations" [operation]}))
        result (json/read-str (:body response))]
    (is (= 200 (:status response)))
    (is (= "no-store" (get-in response [:headers "Cache-Control"])))
    (is (true? (get result "valid")))
    (is (= [junction] (get-in result ["candidate" "junctions"])))
    (is (re-find #"未保存" (get result "note")))
    (is (= [] (get candidate "junctions")))
    (is (= 422 (:status (handler (request {"case" candidate "operations" [operation] "extra" true})))))
    (is (= 422 (:status (handler (request {"case" candidate "operations" [{"action" "guess"}]})))))))
