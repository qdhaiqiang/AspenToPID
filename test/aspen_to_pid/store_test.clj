(ns aspen-to-pid.store-test
  "验证持久化、版本恢复、冲突和 HTTP 接口。"
  (:require [aspen-to-pid.limits :as limits]
            [aspen-to-pid.store :as store]
            [aspen-to-pid.web :as web]
            [aspen-to-pid.t101-overlay-evidence :as overlay-evidence]
            [clojure.data.json :as json]
            [clojure.java.io :as io]
            [integrant.core :as ig]
            [migratus.core :as migratus]
            [ring.adapter.undertow :as undertow]
            [clojure.test :refer [deftest is testing]]))

(def ^:private library
  {"symbols" [{"id" "tower" "kind" "distillation-column" "name" "塔" "shape" "rect" "color" "#e5efff" "source" "测试"}
              {"id" "heat" "kind" "heat-exchanger" "name" "换热器" "shape" "ellipse" "color" "#fff1d6" "source" "测试"}
              {"id" "pump" "kind" "pump" "name" "泵" "shape" "ellipse" "color" "#dff4e8" "source" "测试"}
              {"id" "vessel" "kind" "vessel" "name" "容器" "shape" "rect" "color" "#e8e7fc" "source" "测试"}
              {"id" "other" "kind" "other" "name" "其他" "shape" "rect" "color" "#f2f4f6" "source" "测试"}]
   "mapping" {"distillation-column" "tower" "heat-exchanger" "heat" "pump" "pump" "vessel" "vessel" "other" "other"}})

(defn- sample
  "构建带位置和折点的测试图纸快照。"
  []
  (merge library {"case" (json/read-str (slurp (io/file "fixtures/synthetic/fine-methanol-water.json")))
                  "positions" {"unit:column-01" {"x" 10 "y" 20}}
                  "routes" {"stream:cooled" [{"x" 50 "y" 60}]}}))

(defn- with-database
  "在独立临时 SQLite 文件中运行测试，之后删除文件。"
  [f]
  (let [directory (.toFile (java.nio.file.Files/createTempDirectory "aspen-p0-test" (make-array java.nio.file.attribute.FileAttribute 0)))
        file (io/file directory "test.sqlite")]
    (try (f (store/open-database! (.getPath file)) (.getPath file))
         (finally (doseq [item (reverse (file-seq directory))] (io/delete-file item true))))))

(defn- code-of
  "提取预期业务异常的错误码。"
  [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo error (:error/code (ex-data error)))))

(deftest version-roundtrip
  (with-database
    (fn [db path]
      (let [first-version (store/create-asset! db "drawing" "d1" "测试图纸" (sample) "初始")
            changed (-> (sample) (assoc-in ["positions" "unit:column-01" "x"] 99)
                        (assoc-in ["routes" "stream:cooled" 0 "y"] 80))
            second-version (store/save-version! db "drawing" "d1" 1 changed "移动")]
        (is (= 1 (:version first-version)))
        (is (= 2 (:version second-version)))
        (is (= :conflict (code-of #(store/save-version! db "drawing" "d1" 1 (sample) "冲突"))))
        (let [restored (store/restore-version! db "drawing" "d1" 2 1 "恢复")
              reopened (store/open-database! path)]
          (is (= 3 (:version restored)))
          (is (= 1 (:restored_from restored)))
          (is (= (sample) (:snapshot (store/get-version reopened "drawing" "d1" nil))))
          (is (= changed (:snapshot (store/get-version reopened "drawing" "d1" 2))))
          (is (= [3 2 1] (mapv :version (store/list-versions reopened "drawing" "d1")))))))))

(deftest field-provenance-survives-versioning
  (with-database
    (fn [db _]
      (let [initial (sample)
            updated (assoc-in initial ["case" "streams" 0 "field_provenance" "temperature_k"]
                              {"origin" "manual" "original_value" nil "original_origin" "unknown"})]
        (store/create-asset! db "drawing" "provenance-test" "来源测试" initial "初始")
        (store/save-version! db "drawing" "provenance-test" 1 updated "人工修改")
        (is (= updated (:snapshot (store/get-version db "drawing" "provenance-test" 2))))
        (is (= initial (:snapshot (store/get-version db "drawing" "provenance-test" 1))))))))

(deftest catalog-record-survives-versioning
  (with-database
    (fn [db _]
      (let [initial (sample)
            catalog {"asset_version" "candidate-1" "license" "待确认" "drawing_scope" "PFD 示意"
                     "cad_block" "待核对" "ports" "入口、出口待核对" "review_status" "unreviewed"}
            updated (assoc-in initial ["symbols" 0 "catalog"] catalog)]
        (store/create-asset! db "drawing" "catalog-test" "图例登记测试" initial "初始")
        (store/save-version! db "drawing" "catalog-test" 1 updated "登记")
        (is (= updated (:snapshot (store/get-version db "drawing" "catalog-test" 2))))
        (is (= :invalid (code-of #(store/save-version! db "drawing" "catalog-test" 2
                                (assoc-in updated ["symbols" 0 "catalog" "review_status"] "approved") "无效"))))))))

(deftest label-offset-survives-versioning
  (with-database
    (fn [db _]
      (let [initial (sample) updated (assoc initial "label_offsets" {"stream:cooled" {"distance" 0.7 "offset" 120}})]
        (store/create-asset! db "drawing" "label-test" "标注测试" initial "初始")
        (store/save-version! db "drawing" "label-test" 1 updated "标注位置")
        (is (= updated (:snapshot (store/get-version db "drawing" "label-test" 2))))
        (is (= :invalid (code-of #(store/save-version! db "drawing" "label-test" 2
                                (assoc-in updated ["label_offsets" "stream:cooled" "distance"] 2) "无效"))))))))

(deftest stream-number-position-is-versioned-and-validated
  (with-database
    (fn [db _]
      (let [initial (sample)
            updated (assoc initial "label_offsets" {"stream:cooled" {"distance" 0.7 "offset" 120 "badge_distance" 0.2}})]
        (store/create-asset! db "drawing" "badge-test" "编号框测试" initial "初始")
        (is (= 2 (:version (store/save-version! db "drawing" "badge-test" 1 updated "编号位置"))))
        (is (= updated (:snapshot (store/get-version db "drawing" "badge-test" 2))))
        (doseq [invalid [-0.1 1.1 "0.5" nil]]
          (is (= :invalid (code-of #(store/save-version! db "drawing" "badge-test" 2
                                  (assoc-in updated ["label_offsets" "stream:cooled" "badge_distance"] invalid) "无效")))))))))

(deftest concurrent-saves
  (with-database
    (fn [db path]
      (store/create-asset! db "drawing" "d2" "并发测试" (sample) "初始")
      (let [other (store/open-database! path)
            start (promise)
            work (fn [target] @start
                   (try (:version (store/save-version! target "drawing" "d2" 1 (sample) "并发"))
                        (catch clojure.lang.ExceptionInfo error (:error/code (ex-data error)))))
            a (future (work db)) b (future (work other))]
        (deliver start true)
        (is (= #{2 :conflict} #{@a @b}))
        (is (= [2 1] (mapv :version (store/list-versions db "drawing" "d2"))))))))

(deftest rejected-invalid-snapshot
  (with-database
    (fn [db _]
      (let [bad-point (assoc-in (sample) ["positions" "unit:unknown"] {"x" 1 "y" 2})
            bad-flow (assoc-in (sample) ["case" "streams" 1 "mass_flow_kg_h"] 49)]
        (is (= :invalid (code-of #(store/create-asset! db "drawing" "bad1" "错误坐标" bad-point ""))))
        (is (= :invalid (code-of #(store/create-asset! db "drawing" "bad2" "失衡" bad-flow ""))))
        (is (empty? (store/list-assets db "drawing")))))))

(deftest library-restoration
  (with-database
    (fn [db _]
      (store/create-asset! db "library" "default" "图例" library "初始")
      (let [changed (assoc-in library ["symbols" 0 "name"] "新塔图例")]
        (store/save-version! db "library" "default" 1 changed "修改")
        (is (= library (:snapshot (store/restore-version! db "library" "default" 2 1 "恢复"))))
        (is (= changed (:snapshot (store/get-version db "library" "default" 2))))))))

(defn- request
  "构造直接调用 Ring 处理器的 JSON 请求。"
  [method uri body]
  {:request-method method :uri uri :headers {"content-type" "application/json"}
   :body (java.io.ByteArrayInputStream. (.getBytes (json/write-str body) "UTF-8"))})

(deftest http-versioning
  (with-database
    (fn [db _]
      (let [handler (web/handler db)
            create (handler (request :post "/api/assets/library" {"name" "图例库" "snapshot" library}))
            created (json/read-str (:body create))
            save (handler (request :post "/api/assets/library/default/versions"
                                   {"expected_version" 1 "snapshot" library}))
            stale (handler (request :post "/api/assets/library/default/versions"
                                    {"expected_version" 1 "snapshot" library}))
            invalid (handler (request :post "/api/assets/drawing" {"name" "坏数据" "snapshot" {}}))
            cad (handler (request :post "/api/cad/jobs" {}))]
        (is (= 201 (:status create)))
        (is (= "default" (get created "id")))
        (is (= 201 (:status save)))
        (is (= 409 (:status stale)))
        (is (= 422 (:status invalid)))
        (is (= 501 (:status cad)))
        (is (= 422 (:status (handler (assoc-in (request :post "/api/cad/jobs" {}) [:headers "origin"] "https://evil.example")))))))))

(deftest dxf-audit-transaction
  (with-database
    (fn [db path]
      (let [audit {"file_sha256" (apply str (repeat 64 "a")) "base_version" 1
                   "reviewer" "工程师" "reviewer_authenticated" false
                   "items" [{"key" "node:unit:column-01:position" "decision" "accept"}]}]
        (store/create-asset! db "drawing" "audit1" "审核测试" (sample) "初始")
        (store/save-version! db "drawing" "audit1" 1 (sample) "DXF 审核" audit)
        (let [reopened (store/open-database! path)]
          (is (= audit (:review (store/get-dxf-review reopened "audit1" 2))))
          (is (= 1 (:has_dxf_review (first (store/list-versions reopened "drawing" "audit1")))))
          (is (thrown? Exception (store/save-version! reopened "drawing" "audit1" 2 (sample) "无摘要" {})))
          (is (= 2 (:head_version (store/get-version reopened "drawing" "audit1" nil)))))))))

(deftest ambiguous-json-request-never-creates-an-asset
  (with-database
    (fn [db _]
      (let [handler (web/handler db)
            send (fn [body]
                   (handler {:request-method :post :uri "/api/assets/library"
                             :headers {"content-type" "application/json"}
                             :body (java.io.ByteArrayInputStream. (.getBytes body "UTF-8"))}))
            snapshot (json/write-str library)]
        (doseq [body [(str "{\"name\":\"A\",\"name\":\"B\",\"snapshot\":" snapshot "}")
                      (str "{\"name\":\"A\",\"snapshot\":" snapshot "} {}")]]
          (is (= 422 (:status (send body))))
          (is (empty? (store/list-assets db "library"))))))))

(deftest undertow-request-limit-covers-supported-payloads
  (let [config (ig/read-string (slurp (io/resource "system.edn")))
        server-limit (get-in config [:server/http :max-entity-size])]
    (is (integer? server-limit))
    (is (>= server-limit (+ limits/max-json-request-bytes (* 2 1024 1024)))))
  (with-database
    (fn [db _]
      (let [body (proxy [java.io.InputStream] []
                   (read ([] (throw (io.undertow.server.RequestTooBigException. "synthetic")))
                         ([_ _ _] (throw (io.undertow.server.RequestTooBigException. "synthetic")))))
            response ((web/handler db) {:request-method :post :uri "/api/assets/drawing"
                                        :headers {"content-type" "application/json"} :body body})]
        (is (= 413 (:status response)))
        (is (= "too-large" (get-in (json/read-str (:body response)) ["error" "code"])))))))

(deftest real-undertow-respects-application-request-limits
  (with-database
    (fn [db _]
      (let [config (ig/read-string (slurp (io/resource "system.edn")))
            limit (get-in config [:server/http :max-entity-size])
            server (undertow/run-undertow (web/handler db) {:host "127.0.0.1" :port 0 :max-entity-size limit})]
        (try
          (let [port (.getPort ^java.net.InetSocketAddress (.getAddress (first (.getListenerInfo (.getUndertow server)))))
                client (java.net.http.HttpClient/newHttpClient)
                request (fn [padding]
                          (let [body (json/write-str {"name" "合成" "snapshot" {} "padding" (String. (char-array padding \a))})
                                builder (java.net.http.HttpRequest/newBuilder (java.net.URI/create (str "http://127.0.0.1:" port "/api/assets/drawing")))
                                req (-> builder (.header "Content-Type" "application/json")
                                        (.POST (java.net.http.HttpRequest$BodyPublishers/ofString body)) .build)]
                            (.statusCode (.send client req (java.net.http.HttpResponse$BodyHandlers/ofString)))))]
            ;; Over 2 MiB reaches the contract validator; over 4 MiB is rejected by the application.
            (is (= 422 (request (+ (* 2 1024 1024) 1024))))
            (is (= 413 (request (inc limits/max-json-request-bytes)))))
          (finally (.stop server)))))))

(deftest generated-snapshot-size-limit-is-byte-based-and-atomic
  (is (limits/snapshot-fits? (String. (char-array limits/max-serialized-snapshot-bytes \a))))
  (is (not (limits/snapshot-fits? (String. (char-array (inc limits/max-serialized-snapshot-bytes) \a)))))
  (with-redefs [limits/max-serialized-snapshot-bytes 4]
    (is (limits/snapshot-fits? "中"))
    (is (not (limits/snapshot-fits? "中国"))))
  (with-database
    (fn [db _]
      (let [snapshot (sample) handler (web/handler db)]
        (with-redefs [limits/max-serialized-snapshot-bytes 1]
          (is (= :too-large (code-of #(store/create-asset! db "drawing" "too-large-create" "测试" snapshot "初始"))))
          (is (empty? (store/list-assets db "drawing")))
          (is (= 413 (:status (handler (request :post "/api/assets/drawing" {"name" "中文" "snapshot" snapshot}))))))
        (store/create-asset! db "drawing" "too-large-save" "测试" snapshot "初始")
        (with-redefs [limits/max-serialized-snapshot-bytes 1]
          (is (= :too-large (code-of #(store/save-version! db "drawing" "too-large-save" 1 snapshot "保存"))))
          (is (= :too-large (code-of #(store/restore-version! db "drawing" "too-large-save" 1 1 "恢复")))))
        (is (= [1] (mapv :version (store/list-versions db "drawing" "too-large-save"))))
        (is (= snapshot (:snapshot (store/get-version db "drawing" "too-large-save" nil))))))))

(deftest first-input-source-evidence-is-versioned-and-immutable
  (with-database
    (fn [db path]
      (let [raw (.getBytes (str (char 0xfeff) (slurp "fixtures/synthetic/fine-methanol-water.json")) "UTF-8")
            digest (.digest (java.security.MessageDigest/getInstance "SHA-256") raw)
            sha (apply str (map (fn [b] (format "%02x" (bit-and 255 b))) digest))
            source {"sha256" sha "format" "contract-json" "size_bytes" (alength raw)}
            snapshot (assoc (sample) "input_source" source)]
        (store/create-asset! db "drawing" "input-source-test" "输入来源" snapshot "初始")
        (is (= :not-found (code-of #(store/get-input-source-evidence db "input-source-test" 1 "legacy"))))
        (is (= :invalid (code-of #(store/archive-input-source! db "input-source-test" 1 "legacy" (.getBytes "{}" "UTF-8")))))
        (is (= :not-found (code-of #(store/archive-input-source! db "input-source-test" 1 "missing" raw))))
        (let [saved (store/archive-input-source! db "input-source-test" 1 "legacy" raw)
              again (store/archive-input-source! (store/open-database! path) "input-source-test" 1 "legacy" raw)
              fetched (store/get-input-source-evidence db "input-source-test" 1 "legacy")]
          (is (= sha (:source_sha256 saved) (:source_sha256 again) (:source_sha256 fetched)))
          (is (= (seq raw) (seq (:source_bytes fetched))))
          (is (= (alength raw) (:source_size_bytes fetched)))
          (is (thrown? Exception (next.jdbc/execute! (:datasource db) ["UPDATE input_source_evidence SET source_bytes = x'00' WHERE drawing_id = ?" "input-source-test"])))
          (is (thrown? Exception (next.jdbc/execute! (:datasource db) ["DELETE FROM input_source_evidence WHERE drawing_id = ?" "input-source-test"]))))
        (store/save-version! db "drawing" "input-source-test" 1 snapshot "后续")
        (is (= sha (:source_sha256 (store/get-input-source-evidence db "input-source-test" 2 "legacy"))))
        (is (= 3 (:version (store/restore-version! db "drawing" "input-source-test" 2 1 "恢复"))))
        (is (= sha (:source_sha256 (store/get-input-source-evidence db "input-source-test" 3 "legacy"))))
        (is (= (seq raw) (seq (:source_bytes (store/get-input-source-evidence db "input-source-test" 1 "legacy")))))))))

(deftest t101-overlay-evidence-is-immutable-and-version-bound
  (with-database
    (fn [db path]
      (let [raw (java.nio.file.Files/readAllBytes (.toPath (io/file "fixtures/synthetic/t101-overlay.json")))
            digest (.digest (java.security.MessageDigest/getInstance "SHA-256") raw)
            sha (apply str (map (fn [b] (format "%02x" (bit-and 255 b))) digest))
            model (json/read-str (slurp "fixtures/synthetic/t101-overlay-model.json"))
            model (update model "streams" #(mapv (fn [stream] (assoc stream "field_provenance"
                                                                      {"tag" {"origin" "imported" "source_reference" (str "sha256:" sha " / stream_mapping/" (get stream "tag") "/aspen_stream")}})) %))
            snapshot (-> (sample) (assoc "case" model "positions" {} "routes" {}))
            handler (web/handler db) uri (str "/api/drawings/overlay-test/versions/1/t101-overlays/legacy/" sha)
            binary-request (fn [bytes origin] {:request-method :post :uri uri :headers {"content-type" "application/octet-stream" "host" "localhost" "origin" origin}
                                               :body (java.io.ByteArrayInputStream. bytes)})]
        (store/create-asset! db "drawing" "overlay-test" "合成映射" snapshot "初始")
        (is (= :not-found (code-of #(store/get-t101-overlay-evidence db "overlay-test" 1 "legacy" sha))))
        (is (= 422 (:status (handler (binary-request raw "https://evil.example")))))
        (is (= 422 (:status (handler (binary-request (.getBytes "{}" "UTF-8") "http://localhost")))))
        (is (= 200 (:status (handler (binary-request raw "http://localhost")))))
        (is (= 200 (:status (handler (binary-request raw "http://localhost")))))
        (let [fetched (store/get-t101-overlay-evidence (store/open-database! path) "overlay-test" 1 "legacy" sha)
              download (handler {:request-method :get :uri (str uri "/file")})]
          (is (= (seq raw) (seq (:source_bytes fetched))))
          (is (= 200 (:status download)))
          (is (= (seq raw) (seq (.readAllBytes ^java.io.InputStream (:body download)))))
          (is (thrown? Exception (next.jdbc/execute! (:datasource db) ["UPDATE t101_overlay_evidence SET source_bytes=x'00' WHERE drawing_id=?" "overlay-test"])))
          (is (thrown? Exception (next.jdbc/execute! (:datasource db) ["DELETE FROM t101_overlay_evidence WHERE drawing_id=?" "overlay-test"]))))
        (store/save-version! db "drawing" "overlay-test" 1 snapshot "未改动工况")
        (is (= (seq raw) (seq (:source_bytes (store/get-t101-overlay-evidence db "overlay-test" 2 "legacy" sha)))))
        (let [changed (assoc-in snapshot ["case" "streams" 0 "pressure_pa_abs"] 200000)]
          (store/save-version! db "drawing" "overlay-test" 2 changed "工况变化")
          (is (= :invalid (code-of #(store/archive-t101-overlay! db "overlay-test" 3 "legacy" sha raw))))
          (is (= (seq raw) (seq (:source_bytes (store/get-t101-overlay-evidence db "overlay-test" 3 "legacy" sha)))))
          (is (= (seq raw) (seq (:source_bytes (store/get-t101-overlay-evidence db "overlay-test" 1 "legacy" sha))))))
        (is (= :invalid (code-of #(store/get-t101-overlay-evidence db "overlay-test" 1 "legacy" "invalid"))))
        (is (= :not-found (code-of #(store/get-t101-overlay-evidence db "overlay-test" 1 "missing" sha))))
        (store/create-asset! db "drawing" "overlay-race" "并发合成映射" snapshot "初始")
        (let [other (store/open-database! path) start (promise)
              work (fn [target] @start (store/archive-t101-overlay! target "overlay-race" 1 "legacy" sha raw))
              first-write (future (work db)) second-write (future (work other))]
          (deliver start true)
          (is (= sha (:source_sha256 @first-write) (:source_sha256 @second-write)))
          (is (= (seq raw) (seq (:source_bytes (store/get-t101-overlay-evidence db "overlay-race" 1 "legacy" sha))))))
        (migratus/rollback {:store :database :migration-dir "migrations" :db {:datasource (:datasource db)}}) ;; 先回退空的校审记录表。
        (migratus/rollback {:store :database :migration-dir "migrations" :db {:datasource (:datasource db)}}) ;; 先回退空的知识库版本表。
        (migratus/rollback {:store :database :migration-dir "migrations" :db {:datasource (:datasource db)}}) ;; 回退仅含迁移记录的会话表。
        (migratus/rollback {:store :database :migration-dir "migrations" :db {:datasource (:datasource db)}}) ;; 空 CAD 基线表。
        (is (thrown? Exception (migratus/rollback {:store :database :migration-dir "migrations" :db {:datasource (:datasource db)}})))
        (is (= (seq raw) (seq (:source_bytes (store/get-t101-overlay-evidence db "overlay-test" 1 "legacy" sha)))))))))

(deftest continuous-candidate-overlay-evidence-retains-value-checks
  (let [raw (java.nio.file.Files/readAllBytes (.toPath (io/file "fixtures/synthetic/t101-overlay.json")))
        digest (.digest (java.security.MessageDigest/getInstance "SHA-256") raw)
        sha (apply str (map (fn [b] (format "%02x" (bit-and 255 b))) digest))
        overlay (json/read-str (String. raw "UTF-8"))
        base (json/read-str (slurp "fixtures/synthetic/t101-overlay-model.json"))
        model (-> base
                  (assoc-in ["provenance" "origin"] "aspen-export")
                  (assoc-in ["provenance" "notes"] "典型连续精馏候选（待确认）")
                  (update "units" conj {"id" "candidate-vessel"})
                  (update "streams" #(conj (mapv (fn [stream]
                                                    (assoc stream "field_provenance"
                                                           {"tag" {"origin" "imported" "source_reference" (str "sha256:" sha)}})) %)
                                           {"id" "candidate-stream"})))]
    (is (overlay-evidence/matches-version? model overlay sha))
    (is (not (overlay-evidence/matches-version? (assoc-in model ["streams" 0 "mass_flow_kg_h"] 999) overlay sha)))
    (is (not (overlay-evidence/matches-version? (assoc-in model ["provenance" "notes"] "") overlay sha)))
    (is (not (overlay-evidence/matches-version? (update model "streams" conj (first (get model "streams"))) overlay sha)))))

(deftest independent-saves-reject-reuse-of-historical-identities
  (with-database
    (fn [db _]
      (let [plain (sample)
            component {"id" "new-c" "name" "测试组分" "cas" nil}
            unit {"id" "new-u" "name" "测试设备" "type" "other" "ports" [{"id" "feed" "direction" "in"}]}
            port {"id" "new-p" "direction" "in"}
            with-port (update-in plain ["case" "units" 0 "ports"] conj port)
            stream (-> (first (get-in plain ["case" "streams"]))
                       (assoc "id" "new-s" "name" "测试物流" "mass_flow_kg_h" nil "mass_fractions" nil)
                       (assoc-in ["to" "port_id"] "new-p"))
            examples [["component" (update-in plain ["case" "components"] conj component) plain
                       (update-in plain ["case" "components"] conj (assoc component "id" "NEW-C"))]
                      ["unit" (update-in plain ["case" "units"] conj unit) plain
                       (update-in plain ["case" "units"] conj (assoc unit "id" "NEW-U"))]
                      ["port" with-port plain
                       (update-in plain ["case" "units" 0 "ports"] conj (assoc port "id" "NEW-P"))]
                      ["stream" (update-in with-port ["case" "streams"] conj stream) with-port
                       (update-in with-port ["case" "streams"] conj (assoc stream "id" "NEW-S"))]]]
        (doseq [[id initial removed reused] examples]
          (store/create-asset! db "drawing" id id initial "初始")
          (is (= 2 (:version (store/save-version! db "drawing" id 1 removed "删除"))))
          (is (= :invalid (code-of #(store/save-version! db "drawing" id 2 reused "复用"))))
          (is (= [2 1] (mapv :version (store/list-versions db "drawing" id))))
          (is (= removed (:snapshot (store/get-version db "drawing" id nil))))
          (is (= 3 (:version (store/restore-version! db "drawing" id 2 1 "恢复历史"))))
          (is (= 4 (:version (store/save-version! db "drawing" id 3 initial "继续编辑")))))))))

(deftest independent-history-check-is-atomic-with-concurrent-saves
  (with-database
    (fn [db path]
      (let [plain (sample) unit {"id" "old-u" "name" "历史设备" "type" "other" "ports" [{"id" "in" "direction" "in"}]}
            add (fn [id] (update-in plain ["case" "units"] conj (assoc unit "id" id)))
            _ (store/create-asset! db "drawing" "identity-race" "并发身份" (add "old-u") "初始")
            _ (store/save-version! db "drawing" "identity-race" 1 plain "删除")
            other (store/open-database! path) start (promise)
            save (fn [target snapshot] @start (try (:version (store/save-version! target "drawing" "identity-race" 2 snapshot "并发"))
                                                  (catch clojure.lang.ExceptionInfo error (:error/code (ex-data error)))))
            invalid (future (save db (add "OLD-U"))) good (future (save other (add "new-u")))]
        (deliver start true)
        (is (= 3 @good))
        (is (contains? #{:invalid :conflict} @invalid))
        (is (= (add "new-u") (:snapshot (store/get-version db "drawing" "identity-race" nil))))
        (is (= [3 2 1] (mapv :version (store/list-versions db "drawing" "identity-race"))))))))

(deftest input-source-evidence-checks-declared-format
  (with-database
    (fn [db _]
      (doseq [[id source-format raw accepted?]
              [["flow" "flowsheet-json" (.getBytes (slurp "fixtures/import/synthetic-flowsheet.json") "UTF-8") true]
               ["legacy-run" "legacy-t101-json" (.getBytes "{\"model\":\"RADFRAC / continuous\",\"status\":\"ASPEN_RUN_COMPLETED\"}" "UTF-8") true]
               ["wrong-format" "contract-json" (.getBytes (slurp "fixtures/import/synthetic-flowsheet.json") "UTF-8") false]]]
        (let [sha (apply str (map (fn [b] (format "%02x" (bit-and 255 b)))
                                  (.digest (java.security.MessageDigest/getInstance "SHA-256") raw)))
              snapshot (assoc (sample) "input_source" {"sha256" sha "format" source-format "size_bytes" (alength raw)})]
          (store/create-asset! db "drawing" id id snapshot "初始")
          (if accepted?
            (do (store/archive-input-source! db id 1 "legacy" raw)
                (is (= (seq raw) (seq (:source_bytes (store/get-input-source-evidence db id 1 "legacy"))))))
            (is (= :invalid (code-of #(store/archive-input-source! db id 1 "legacy" raw))))))))))

(deftest input-source-inheritance-requires-every-binding-field
  (with-database
    (fn [db _]
      (let [raw (.getBytes (slurp "fixtures/synthetic/fine-methanol-water.json") "UTF-8")
            sha (apply str (map (fn [b] (format "%02x" (bit-and 255 b)))
                                (.digest (java.security.MessageDigest/getInstance "SHA-256") raw)))
            binding {"sha256" sha "format" "contract-json" "size_bytes" (alength raw)}
            original (assoc (sample) "input_source" binding)]
        (doseq [[id changed] [["digest" (assoc binding "sha256" (apply str (repeat 64 "a")))]
                              ["format" (assoc binding "format" "flowsheet-json")]
                              ["size" (update binding "size_bytes" inc)]]]
          (store/create-asset! db "drawing" id id original "初始")
          (store/archive-input-source! db id 1 "legacy" raw)
          (store/save-version! db "drawing" id 1 (assoc original "input_source" changed) "变更登记")
          (is (= :not-found (code-of #(store/get-input-source-evidence db id 2 "legacy")))))
        (store/create-asset! db "drawing" "missing-source" "未归档" original "初始")
        (is (= 2 (:version (store/save-version! db "drawing" "missing-source" 1 original "正常保存"))))
        (is (= :not-found (code-of #(store/get-input-source-evidence db "missing-source" 2 "legacy"))))))))

(deftest concurrent-version-saves-inherit-input-source-once
  (with-database
    (fn [db path]
      (let [raw (.getBytes (slurp "fixtures/synthetic/fine-methanol-water.json") "UTF-8")
            sha (apply str (map (fn [b] (format "%02x" (bit-and 255 b)))
                                (.digest (java.security.MessageDigest/getInstance "SHA-256") raw)))
            snapshot (assoc (sample) "input_source" {"sha256" sha "format" "contract-json" "size_bytes" (alength raw)})
            _ (store/create-asset! db "drawing" "inherit-race" "并发版本" snapshot "初始")
            _ (store/archive-input-source! db "inherit-race" 1 "legacy" raw)
            other (store/open-database! path) start (promise)
            work (fn [target] @start (try (:version (store/save-version! target "drawing" "inherit-race" 1 snapshot "并发"))
                                          (catch clojure.lang.ExceptionInfo error (:error/code (ex-data error)))))
            a (future (work db)) b (future (work other))]
        (deliver start true)
        (is (= #{2 :conflict} #{@a @b}))
        (is (= [2 1] (mapv :version (store/list-versions db "drawing" "inherit-race"))))
        (is (= (seq raw) (seq (:source_bytes (store/get-input-source-evidence db "inherit-race" 2 "legacy")))))))))

(deftest input-source-concurrent-archive-and-corruption-detection
  (with-database
    (fn [db path]
      (let [raw (.getBytes (slurp "fixtures/synthetic/fine-methanol-water.json") "UTF-8")
            sha (apply str (map (fn [b] (format "%02x" (bit-and 255 b)))
                                (.digest (java.security.MessageDigest/getInstance "SHA-256") raw)))
            snapshot (assoc (sample) "input_source" {"sha256" sha "format" "contract-json" "size_bytes" (alength raw)})
            _ (store/create-asset! db "drawing" "archive-race" "并发" snapshot "初始")
            other (store/open-database! path) start (promise)
            work (fn [target] @start (store/archive-input-source! target "archive-race" 1 "legacy" raw))
            a (future (work db)) b (future (work other))]
        (deliver start true)
        (is (= sha (:source_sha256 @a) (:source_sha256 @b)))
        (is (= (seq raw) (seq (:source_bytes (store/get-input-source-evidence db "archive-race" 1 "legacy")))))
        ;; 模拟数据库被外部篡改，而不是通过产品接口更新。
        (next.jdbc/execute! (:datasource db) ["DROP TRIGGER input_source_evidence_no_update"])
        (next.jdbc/execute! (:datasource db) ["UPDATE input_source_evidence SET source_bytes = x'7B7D' WHERE drawing_id = ?" "archive-race"])
        (is (= :invalid (code-of #(store/get-input-source-evidence db "archive-race" 1 "legacy"))))
        (is (= :invalid (code-of #(store/save-version! db "drawing" "archive-race" 1 snapshot "损坏证据"))))
        (is (= 1 (:head_version (store/get-version db "drawing" "archive-race" nil))))
        (is (= [1] (mapv :version (store/list-versions db "drawing" "archive-race"))))))))
