(ns aspen-to-pid.branch-draft-test
  (:require [aspen-to-pid.branch-draft :as draft]
            [aspen-to-pid.branch-edit :as edit]
            [aspen-to-pid.branch-impact :as impact]
            [aspen-to-pid.contract :as contract]
            [aspen-to-pid.branch-layout-check :as branch-layout]
            [aspen-to-pid.branch-apply-preview :as apply-preview]
            [aspen-to-pid.branch-history :as history]
            [aspen-to-pid.branch-topology :as topology]
            [aspen-to-pid.pid :as pid]
            [aspen-to-pid.store :as store]
            [aspen-to-pid.web :as web]
            [migratus.core :as migratus]
            [aspen-to-pid.repository :as repo]
            [clojure.java.io :as io]
            [next.jdbc :as jdbc]
            [clojure.data.json :as json]
            [clojure.test :refer [deftest is]]))
(defn- base [] (json/read-str (slurp "fixtures/synthetic/fine-methanol-water.json")))
(defn- add-junction [] {"action" "add-junction" "junction" {"id" "j1" "name" "合成连接点"
  "source" {"origin" "unknown" "source_reference" nil} "ports" [{"id" "in" "direction" "in"} {"id" "out" "direction" "out"}]}})
(defn- added-unit []
  {"id" "unit-new" "name" "新增合成泵" "type" "pump" "tag" "P-201"
   "ports" [{"id" "in" "direction" "in" "side" "left" "field_provenance" {"side" {"origin" "manual" "source_reference" "端口依据"}}} {"id" "out" "direction" "out" "side" "right" "field_provenance" {"side" {"origin" "manual" "source_reference" "端口依据"}}}]
   "field_provenance" {"name" {"origin" "manual" "source_reference" "显式设备依据"}
                       "type" {"origin" "manual" "source_reference" "显式设备依据"}
                       "tag" {"origin" "manual" "source_reference" "显式设备依据"}}})

(defn- apply-event [& operations] {"kind" "apply" "operations" (vec operations)})

(deftest branch-device-position-replays-with-undo-and-redo
  (let [source (base) add (apply-event (add-junction))
        move {"kind" "move-unit" "unit_id" "column-01" "x" 321 "y" 456}
        events [add move {"kind" "undo"} {"kind" "redo"}]
        result (draft/replay source events)]
    (is (= {"column-01" {"x" 321 "y" 456}} (:unit_positions result)))
    (is (= {} (:unit_positions (draft/replay source [add move {"kind" "undo"}]))))
    (is (= source (base)))
    (is (thrown? clojure.lang.ExceptionInfo (draft/replay source [(assoc move "unit_id" "missing")])))
    (is (thrown? clojure.lang.ExceptionInfo (draft/replay source [move move])))
    (is (thrown? clojure.lang.ExceptionInfo (draft/replay source [(assoc move "x" 1000001)])))))

(deftest replays-batches-and-undo-without-changing-source
  (let [source (base) original source
        add (apply-event (add-junction))
        add-port (apply-event {"action" "add-junction-port" "junction_id" "j1" "port" {"id" "extra" "direction" "out"} "reason" "合成依据"})
        result (draft/replay source [add add-port {"kind" "undo"}])]
    (is (= original source))
    (is (= "0.1.0" (get source "schema_version")))
    (is (= "0.3.0" (get-in result [:candidate "schema_version"])))
    (is (= 2 (count (get-in result [:candidate "junctions" 0 "ports"]))))
    (is (= ["j1"] (:reserved_junctions result)))
    (is (= ["extra" "in" "out"] (get (:reserved_ports result) "j1")))
    (is (= 1 (count (:changes result))))
    (is (re-find #"未修改正式图纸" (:note result)))))

(deftest cannot-reuse-retired-identities-after-undo-or-deletion
  (let [source (base) add (apply-event (add-junction)) undo {"kind" "undo"}
        remove (apply-event {"action" "remove-junction" "id" "j1" "reason" "合成删除依据"})
        variant (apply-event (assoc-in (add-junction) ["junction" "id"] "J1"))
        port (apply-event {"action" "add-junction-port" "junction_id" "j1" "port" {"id" "extra" "direction" "out"} "reason" "合成"})]
    (is (thrown? clojure.lang.ExceptionInfo (draft/replay source [add undo add])))
    (is (thrown? clojure.lang.ExceptionInfo (draft/replay source [add remove variant])))
    (is (thrown? clojure.lang.ExceptionInfo (draft/replay source [add port undo port])))))

(deftest rejects-untrusted-events-invalid-results-and-ambiguous-source
  (let [source (base) add (apply-event (add-junction))]
    (doseq [events [[{"kind" "undo"}] [{"kind" "apply" "operations" []}]
                    [{"kind" "apply" "operations" [(add-junction)] "extra" true}]
                    [{"kind" "guess"}] (vec (repeat 101 add))]]
      (is (thrown? clojure.lang.ExceptionInfo (draft/replay source events))))
    (is (thrown? clojure.lang.ExceptionInfo (draft/replay (assoc source "unexpected" true) [])))
    (is (thrown? clojure.lang.ExceptionInfo (draft/replay (update source "components" conj
                                                  (assoc (first (get source "components")) "id" "METHANOL")) [])))))

(defn- snapshot []
  {"case" (base) "positions" {} "routes" {} "pid" nil "label_offsets" {} "edit_journal" []
   "symbols" (mapv (fn [[id kind]] {"id" id "kind" kind "name" id "shape" "rect" "color" "#ffffff" "source" "测试"})
                    [["t" "distillation-column"] ["h" "heat-exchanger"] ["p" "pump"] ["v" "vessel"] ["o" "other"]])
   "mapping" {"distillation-column" "t" "heat-exchanger" "h" "pump" "p" "vessel" "v" "other" "o"}})
(defn- with-db [f]
  (let [dir (.toFile (java.nio.file.Files/createTempDirectory "aspen-branch-draft-test" (make-array java.nio.file.attribute.FileAttribute 0)))]
    (try (f (store/open-database! (.getPath (io/file dir "test.sqlite"))))
         (finally (doseq [item (reverse (file-seq dir))] (io/delete-file item true))))))
(defn- code-of [f] (try (f) nil (catch clojure.lang.ExceptionInfo e (:error/code (ex-data e)))))
(def draft-id "a0000000-0000-4000-8000-000000000001")
(def second-id "a0000000-0000-4000-8000-000000000002")

(deftest branch-layout-checks-object-ownership-and-finite-values
  (let [source (snapshot)
        candidate (:candidate (draft/replay (get source "case") [(apply-event (add-junction))]))
        content (assoc source "case" candidate
                       "positions" {"junction:j1" {"x" 12 "y" 34}}
                       "routes" {"stream:feed" [{"x" 1 "y" 2}]}
                       "label_offsets" {"stream:feed" {"distance" 0.5 "offset" -4}})
        before content]
    (is (:valid (branch-layout/check candidate content)))
    (doseq [broken [(assoc-in content ["positions" "junction:unknown"] {"x" 1 "y" 2})
                    (assoc-in content ["positions" "junction:j1" "x"] Double/NaN)
                    (assoc-in content ["positions" "junction:j1" "extra"] 1)
                    (assoc-in content ["routes" "stream:unknown"] [])
                    (assoc-in content ["routes" "stream:feed"] (vec (repeat 1001 {"x" 1 "y" 2})))
                    (assoc-in content ["routes" "stream:feed" 0 "y"] Double/POSITIVE_INFINITY)
                    (assoc-in content ["label_offsets" "stream:unknown"] {"distance" 0.5 "offset" 0})
                    (assoc-in content ["label_offsets" "stream:feed" "distance"] 1.1)
                    (dissoc content "positions")]]
      (is (false? (:valid (branch-layout/check candidate broken)))))
    (is (= before content))
    (is (thrown? clojure.lang.ExceptionInfo
                 (apply-preview/preview source nil "legacy" candidate
                                        {:junction_positions {"unknown" {"x" 1 "y" 2}}
                                         :route_overrides {} :label_overrides {}})))))

(deftest branch-drawing-candidate-check-retains-formal-save-gate
  (let [source (snapshot)
        candidate (:candidate (draft/replay (get source "case") [(apply-event (add-junction))]))
        simulated (:snapshot (apply-preview/preview source nil "legacy" candidate
                                                     {:junction_positions {"j1" {"x" 12 "y" 34}}
                                                      :route_overrides {} :label_overrides {}}))
        model-check #(true? (:candidate_contract_ok (topology/check-complete-candidate %)))
        check #(contract/validate-branch-preview-snapshot % model-check branch-layout/check)
        sheet (fn [id content] {"id" id "kind" "pfd" "title" id "drawing_number" "" "revision" ""
                                "scale" "" "date" "" "drawn_by" "" "checked_by" "" "approved_by" ""
                                "description" "" "snapshot" content})
        book {"schema_version" "1.0.0" "active_id" "s1"
              "project" {"company" "" "project_name" "" "project_number" "" "client" "" "discipline" ""}
              "sheets" [(sheet "s1" simulated) (sheet "s2" source)]}
        multi (assoc simulated "drawing_book" book)]
    (is (nil? (check simulated)))
    (is (nil? (check multi)))
    (is (some? (contract/validate-snapshot "drawing" simulated)))
    (is (some? (contract/validate-snapshot "drawing" multi)))
    (doseq [bad [(assoc simulated "unexpected" true)
                 (assoc simulated "input_source" {"sha256" "bad" "format" "contract-json" "size_bytes" 1})
                 (assoc simulated "mapping" {})
                 (assoc simulated "annotations" [{"id" "a" "kind" "polyline" "points" []}])
                 (assoc simulated "pid" {"unexpected" true})
                 (assoc-in simulated ["case" "junctions" 0 "ports"] [])
                 (assoc-in simulated ["positions" "junction:missing"] {"x" 1 "y" 2})
                 (assoc-in multi ["drawing_book" "sheets" 1 "snapshot" "mapping"] {})
                 (assoc-in multi ["drawing_book" "sheets" 0 "snapshot" "positions" "junction:j1" "x"] 999)
                 (assoc-in multi ["drawing_book" "active_id"] "missing")]]
      (is (some? (check bad))))
    (is (= source (snapshot)))
    (with-db (fn [db]
               (is (= :invalid (code-of #(store/create-asset! db "drawing" "branch-prohibited" "合成" simulated "初始"))))))))

(deftest stores-immutable-preview-with-idempotent-retry-and-stale-base
  (with-db
    (fn [db]
      (let [snap (snapshot) events [(apply-event (add-junction))]]
        (store/create-asset! db "drawing" "branch-drawing" "合成" snap "初始")
        (let [saved (store/create-branch-preview-record! db "branch-drawing" 1 "legacy" draft-id "支路草稿" events)
              retry (store/create-branch-preview-record! db "branch-drawing" 1 "legacy" draft-id "支路草稿" events)]
          (is (= draft-id (:id saved)))
          (is (= (:candidate saved) (:candidate retry)))
          (is (:replay_verified saved))
          (is (= ["j1"] (:reserved_junctions saved)))
          (is (false? (:stale saved)))
          (is (= 1 (count (store/list-branch-preview-records db "branch-drawing"))))
          (is (= 1 (:head_version (store/get-version db "drawing" "branch-drawing" 1))))
          (is (= :conflict (code-of #(store/create-branch-preview-record! db "branch-drawing" 1 "legacy" draft-id "不同名称" events))))
          (is (= :not-found (code-of #(store/get-branch-preview-record db "another-drawing" draft-id))))
          (store/save-version! db "drawing" "branch-drawing" 1 snap "新版本")
          (is (:stale (store/get-branch-preview-record db "branch-drawing" draft-id)))
          (is (:stale (first (store/list-branch-preview-records db "branch-drawing"))))
          (is (= :conflict (code-of #(store/create-branch-preview-record! db "branch-drawing" 1 "legacy" second-id "过期" events))))
          (is (:stale (store/create-branch-preview-record! db "branch-drawing" 1 "legacy" draft-id "支路草稿" events))))))))

(deftest frozen-preview-stays-readable-if-current-replay-changes
  (with-db
    (fn [db]
      (let [snap (snapshot) events [(apply-event (add-junction))]]
        (store/create-asset! db "drawing" "replay-drawing" "合成" snap "初始")
        (let [saved (store/create-branch-preview-record! db "replay-drawing" 1 "legacy" draft-id "草稿" events)]
          (with-redefs [draft/replay-version "future-version"]
            (let [record (store/get-branch-preview-record db "replay-drawing" draft-id)]
              (is (false? (:replay_verified record)))
              (is (= (:candidate saved) (:candidate record)))
              (is (nil? (:reserved_junctions record)))
              (is (re-find #"仅可查看" (:note record))))))))))

(deftest corrupted-preview-and-failed-insertion-never-change-a-drawing
  (with-db
    (fn [db]
      (let [snap (snapshot) events [(apply-event (add-junction))]]
        (store/create-asset! db "drawing" "corrupt-drawing" "合成" snap "初始")
        (with-redefs [repo/insert-branch-preview-record! (fn [& _] (throw (ex-info "failure" {})))]
          (is (thrown? clojure.lang.ExceptionInfo (store/create-branch-preview-record! db "corrupt-drawing" 1 "legacy" draft-id "草稿" events))))
        (is (empty? (store/list-branch-preview-records db "corrupt-drawing")))
        (store/create-branch-preview-record! db "corrupt-drawing" 1 "legacy" draft-id "草稿" events)
        (jdbc/execute! (:datasource db) ["UPDATE branch_preview_records SET candidate_json = ? WHERE id = ?" "{}" draft-id])
        (is (= :invalid (code-of #(store/get-branch-preview-record db "corrupt-drawing" draft-id))))
        (is (= 1 (:head_version (store/get-version db "drawing" "corrupt-drawing" 1))))
        (is (= snap (:snapshot (store/get-version db "drawing" "corrupt-drawing" 1))))))))

(deftest retry-survives-a-replay-rule-change
  (with-db
    (fn [db]
      (let [events [(apply-event (add-junction))]]
        (store/create-asset! db "drawing" "rule-retry" "合成" (snapshot) "初始")
        (let [saved (store/create-branch-preview-record! db "rule-retry" 1 "legacy" draft-id "草稿" events)]
          (with-redefs [draft/replay (fn [& _] (throw (ex-info "规则变更" {})))]
            (let [retry (store/create-branch-preview-record! db "rule-retry" 1 "legacy" draft-id "草稿" events)]
              (is (= (:candidate saved) (:candidate retry)))
              (is (false? (:replay_verified retry))))))))))

(deftest saved-preview-prevents-destructive-migration-rollback
  (with-db
    (fn [db]
      (store/create-asset! db "drawing" "migration-protect" "合成" (snapshot) "初始")
      (store/create-branch-preview-record! db "migration-protect" 1 "legacy" draft-id "草稿" [(apply-event (add-junction))])
      (let [config {:store :database :migration-dir "migrations" :db {:datasource (:datasource db)}}]
        (migratus/rollback config) ;; 先回退空的校审记录表。
        (migratus/rollback config) ;; 先回退空的知识库版本表。
        (migratus/rollback config) ;; 回退仅含迁移记录的会话表。
        (migratus/rollback config) ;; CAD 导出基线表为空。
        (migratus/rollback config) ;; 新映射附件表为空。
        (is (thrown? Exception (migratus/rollback config)))
        (is (:replay_verified (store/get-branch-preview-record db "migration-protect" draft-id)))
        (is (= 1 (:head_version (store/get-version db "drawing" "migration-protect" 1))))))))

(deftest simultaneous-idempotent-writes-are-atomic-across-connections
  (with-db
    (fn [db]
      (let [other (store/open-database! (:path db)) events [(apply-event (add-junction))]
            gate (promise)]
        (store/create-asset! db "drawing" "concurrent" "合成" (snapshot) "初始")
        (let [run (fn [conn] (future @gate (try (store/create-branch-preview-record! conn "concurrent" 1 "legacy" draft-id "草稿" events)
                                                 (catch Exception e e))))
              a (run db) b (run other)]
          (deliver gate true)
          (let [results [@a @b]]
            (is (every? map? results) (pr-str results))
            (is (= [draft-id draft-id] (mapv :id results)))
            (is (= 1 (count (store/list-branch-preview-records db "concurrent"))))
            (is (= 1 (:head_version (store/get-version db "drawing" "concurrent" 1))))))))))

(deftest branch-draft-http-lifecycle-and-validation
  (with-db
    (fn [db]
      (let [snap (snapshot) _ (store/create-asset! db "drawing" "http-draft" "合成" snap "初始")
            app (web/handler db)
            body {"page_id" "legacy" "client_draft_id" draft-id "name" "合成草稿" "events" [(apply-event (add-junction))]}
            post (fn [data] (app {:request-method :post :uri "/api/drawings/http-draft/versions/1/branch-drafts"
                                  :headers {"content-type" "application/json"}
                                  :body (java.io.ByteArrayInputStream. (.getBytes (json/write-str data) "UTF-8"))}))
            get! (fn [path] (app {:request-method :get :uri path}))
            created (post body) retry (post body)
            loaded (get! (str "/api/drawings/http-draft/branch-drafts/" draft-id))
            listing (get! "/api/drawings/http-draft/branch-drafts")]
        (is (= 201 (:status created) (:status retry)))
        (is (= "no-store" (get-in created [:headers "Cache-Control"])))
        (is (= draft-id (get (json/read-str (:body loaded)) "id")))
        (is (true? (get (json/read-str (:body loaded)) "replay_verified")))
        (is (= 1 (count (get (json/read-str (:body listing)) "items"))))
        (is (= 422 (:status (post (assoc body "extra" true)))))
        (is (= 422 (:status (post (assoc body "client_draft_id" "bad")))))
        (is (= 404 (:status (post (assoc body "client_draft_id" second-id "page_id" "missing")))))
        (is (= 409 (:status (post (assoc body "name" "其他")))))
        (is (= 422 (:status (get! "/api/drawings/http-draft/branch-drafts/bad"))))
        (is (= snap (:snapshot (store/get-version db "drawing" "http-draft" 1))))
        (is (= 1 (:head_version (store/get-version db "drawing" "http-draft" 1))))))))

(deftest replay-endpoint-undoes-saved-events-without-persisting
  (with-db
    (fn [db]
      (let [snap (snapshot) _ (store/create-asset! db "drawing" "undo-replay" "合成" snap "初始")
            events [(apply-event (add-junction)) {"kind" "undo"}]
            app (web/handler db)
            post (fn [payload] (app {:request-method :post :uri "/api/drawings/undo-replay/versions/1/branch-draft-replay"
                                     :headers {"content-type" "application/json"}
                                     :body (java.io.ByteArrayInputStream. (.getBytes (json/write-str payload) "UTF-8"))}))
            response (post {"page_id" "legacy" "events" events})
            result (json/read-str (:body response))]
        (is (= 200 (:status response)))
        (is (= [] (get-in result ["candidate" "junctions"])))
        (is (= ["j1"] (get result "reserved_junctions")))
        (is (= 422 (:status (post {"page_id" "legacy" "events" [{"kind" "undo"}]}))))
        (is (= 404 (:status (post {"page_id" "missing" "events" events}))))
        (is (empty? (store/list-branch-preview-records db "undo-replay")))
        (is (= snap (:snapshot (store/get-version db "drawing" "undo-replay" 1))))
        (store/save-version! db "drawing" "undo-replay" 1 snap "新版本")
        (is (= 409 (:status (post {"page_id" "legacy" "events" events}))))))))

(deftest rename-junction-requires-reason-and-preserves-identity-and-source
  (let [source (base) add (apply-event (add-junction))
        rename {"action" "rename-junction" "id" "j1" "name" "新名称" "reason" "合成变更依据"}
        before (draft/replay source [add]) after (draft/replay source [add (apply-event rename)])
        junction (get-in after [:candidate "junctions" 0]) change (last (:changes after))]
    (is (= "新名称" (get junction "name")))
    (is (= "j1" (get junction "id")))
    (is (= (get-in before [:candidate "junctions" 0 "source"]) (get junction "source")))
    (is (= (get-in before [:candidate "junctions" 0 "ports"]) (get junction "ports")))
    (is (= ["合成连接点" "新名称" "合成变更依据"] ((juxt :before :after :reason) change)))
    (is (= (:candidate before) (:candidate (draft/replay source [add (apply-event rename) {"kind" "undo"}]))))
    (doseq [invalid [(assoc rename "reason" "") (assoc rename "name" "") (assoc rename "name" "合成连接点")
                     (assoc rename "id" "missing") (assoc rename "extra" true)]]
      (is (thrown? clojure.lang.ExceptionInfo (draft/replay source [add (apply-event invalid)]))))))

(deftest explicit-stream-removal-preserves-audit-and-reserves-identities
  (let [source (base) provenance {"origin" "manual" "source_reference" "合成依据"}
        stream {"id" "branch-1" "name" "合成物流" "from" {"junction_id" "j1" "port_id" "out"} "to" nil
                "temperature_k" nil "pressure_pa_abs" nil "mass_flow_kg_h" nil "mass_fractions" nil
                "field_provenance" {"name" provenance "from" provenance "to" provenance}}
        add {"action" "add-stream" "stream" stream}
        remove {"action" "remove-stream" "id" "branch-1" "reason" "合成删除依据"}
        start (apply-event (add-junction) add) removed (draft/replay source [start (apply-event remove)])
        restored (draft/replay source [start (apply-event remove) {"kind" "undo"}])]
    (is (not-any? #(= "branch-1" (get % "id")) (get-in removed [:candidate "streams"])))
    (is (= stream (:before (last (:changes removed)))))
    (is (= "合成删除依据" (:reason (last (:changes removed)))))
    (is (some #(= "branch-1" (get % "id")) (get-in restored [:candidate "streams"])))
    (is (some #{"branch-1"} (:reserved_streams restored)))
    (is (thrown? clojure.lang.ExceptionInfo (draft/replay source [start {"kind" "undo"} start])))
    (is (thrown? clojure.lang.ExceptionInfo (draft/replay source [start (apply-event remove) (apply-event add)])))
    (is (thrown? clojure.lang.ExceptionInfo (draft/replay source [start (apply-event remove) (apply-event (assoc-in add ["stream" "id"] "BRANCH-1"))])))
    (doseq [invalid [(assoc remove "reason" "") (assoc remove "id" "missing") (assoc remove "extra" true)]]
      (is (thrown? clojure.lang.ExceptionInfo (draft/replay source [start (apply-event invalid)]))))))

(deftest explicit-flow-change-survives-replay-undo-and-redo
  (let [source (base) provenance {"origin" "manual" "source_reference" "合成来源"}
        stream {"id" "branch-flow" "name" "合成支路" "from" {"junction_id" "j1" "port_id" "out"} "to" nil
                "temperature_k" nil "pressure_pa_abs" nil "mass_flow_kg_h" nil "mass_fractions" nil
                "field_provenance" {"name" provenance "from" provenance "to" provenance}}
        start (apply-event (add-junction) {"action" "add-stream" "stream" stream})
        change (apply-event {"action" "change-stream-flow" "id" "branch-flow" "value" 35 "reason" "流量依据"})
        undone (draft/replay source [start change {"kind" "undo"}])
        redone (draft/replay source [start change {"kind" "undo"} {"kind" "redo"}])
        saved (last (get-in redone [:candidate "streams"]))]
    (is (nil? (get (last (get-in undone [:candidate "streams"])) "mass_flow_kg_h")))
    (is (= 35 (get saved "mass_flow_kg_h")))
    (is (= "流量依据" (get-in saved ["field_provenance" "mass_flow_kg_h" "source_reference"])))
    (is (= "change-stream-flow" (:action (last (:changes redone)))))
    (is (= source (base)))))

(deftest explicit-composition-change-survives-replay-undo-and-redo
  (let [source (base) provenance {"origin" "manual" "source_reference" "合成来源"}
        stream {"id" "branch-comp" "name" "合成支路" "from" {"junction_id" "j1" "port_id" "out"} "to" nil
                "temperature_k" nil "pressure_pa_abs" nil "mass_flow_kg_h" nil "mass_fractions" nil
                "field_provenance" {"name" provenance "from" provenance "to" provenance}}
        start (apply-event (add-junction) {"action" "add-stream" "stream" stream})
        change (apply-event {"action" "change-stream-composition" "id" "branch-comp" "fractions" {"methanol" 0.4 "water" 0.6} "reason" "组成依据"})
        undone (draft/replay source [start change {"kind" "undo"}])
        redone (draft/replay source [start change {"kind" "undo"} {"kind" "redo"}])
        saved (last (get-in redone [:candidate "streams"]))]
    (is (nil? (get (last (get-in undone [:candidate "streams"])) "mass_fractions")))
    (is (= {"methanol" 0.4 "water" 0.6} (get saved "mass_fractions")))
    (is (= "组成依据" (get-in saved ["field_provenance" "mass_fractions" "source_reference"])))
    (is (= "change-stream-composition" (:action (last (:changes redone)))))
    (is (= source (base)))))

(deftest temperature-change-survives-replay-undo-and-redo
  (let [source (base) change (apply-event {"action" "change-stream-condition" "id" "feed" "field" "temperature_k" "value" 320 "reason" "温度依据"})
        undone (draft/replay source [change {"kind" "undo"}])
        redone (draft/replay source [change {"kind" "undo"} {"kind" "redo"}])
        saved (first (get-in redone [:candidate "streams"]))]
    (is (nil? (get (first (get-in undone [:candidate "streams"])) "temperature_k")))
    (is (= 320 (get saved "temperature_k")))
    (is (= "温度依据" (get-in saved ["field_provenance" "temperature_k" "source_reference"])))
    (is (= "change-stream-condition" (:action (last (:changes redone)))))
    (is (= source (base)))))

(deftest
 large-composition-origin-survives-draft-storage-and-replay
 (with-db
  (fn
   [db]
   (let
    [ids
     (mapv
      (fn* [%1] (str "c" %1 "-" (apply str (repeat 73 "x"))))
      (range 30))
     components
     (mapv (fn* [%1] (hash-map "id" %1 "name" %1 "cas" nil)) ids)
     original
     (merge {"methanol" 0.5, "water" 0.5} (zipmap ids (repeat 0)))
     snap
     (->
      (snapshot)
      (assoc-in ["case" "provenance" "origin"] "manual")
      (assoc-in ["case" "simulation" "run_status"] "unknown")
      (update-in ["case" "components"] into components)
      (assoc-in ["case" "streams" 0 "mass_fractions"] original))
     events
     [(apply-event
       {"action" "change-stream-composition",
        "id" "feed",
        "fractions" {"methanol" 0.4, "water" 0.6},
        "reason" "合成修改依据"})
      {"kind" "undo"}
      {"kind" "redo"}]]
    (is (> (count (json/write-str original)) 2000))
    (store/create-asset!
     db
     "drawing"
     "large-composition"
     "合成"
     snap
     "初始")
    (store/create-branch-preview-record!
     db
     "large-composition"
     1
     "legacy"
     draft-id
     "长组成"
     events)
    (let
     [record
      (store/get-branch-preview-record
       db
       "large-composition"
       draft-id)]
     (is (:replay_verified record))
     (is (= "1.24.0" (:replay_version record)))
     (is (:candidate_drawing_fields_checked (store/get-branch-application-preview db "large-composition" draft-id)))
     (is
      (=
       original
       (json/read-str
        (get-in
         record
         [:candidate
          "streams"
          0
          "field_provenance"
          "mass_fractions"
          "original_json"]))))
     (is
      (=
       {"methanol" 0.4, "water" 0.6}
       (get-in record [:candidate "streams" 0 "mass_fractions"])))
     (is
      (=
       (:candidate (draft/replay (get snap "case") events))
       (:candidate record))))))))

(deftest experimental-formal-branch-commit-is-atomic-and-keeps-old-version
  (with-db (fn [db]
    (let [snap (snapshot) events [(apply-event (add-junction))
                                  {"kind" "move-unit" "unit_id" "column-01" "x" 321 "y" 456}]]
      (store/create-asset! db "drawing" "formal-test" "合成" snap "初始")
      (store/create-branch-preview-record! db "formal-test" 1 "legacy" draft-id "草稿" events)
      (let [saved (store/experimental-commit-branch-draft! db "formal-test" draft-id 1)]
        (is (= 2 (:version saved)))
        (is (= "0.3.0" (get-in saved [:snapshot "case" "schema_version"])))
        (is (= {"x" 321 "y" 456} (get-in saved [:snapshot "positions" "unit:column-01"])))
        (is (= snap (:snapshot (store/get-version db "drawing" "formal-test" 1))))
        (is (= :invalid (code-of #(store/save-version! db "drawing" "formal-test" 2 snap "禁止降级"))))
        (is (= :invalid (code-of #(store/restore-version! db "drawing" "formal-test" 2 1 "禁止降级"))))
        (let [app (web/handler db nil) uri "/api/assets/drawing/formal-test/versions/2"]
          (is (= 409 (:status (app {:request-method :get :uri uri}))))
          (is (= 200 (:status (app {:request-method :get :uri uri :query-string "branch_model=1"}))))
          (is (= 200 (:status (app {:request-method :get :uri "/api/assets/drawing/formal-test/versions/1"})))))
        (let [report (:evidence (store/get-drawing-evidence db "formal-test" 2))
              issues (set (map #(get % "code") (get report "issues")))]
          (is (= "j1" (get-in report ["pages" 0 "junctions" 0 "id"])))
          (is (contains? issues "JUNCTION_SOURCE_PENDING"))
          (is (contains? issues "JUNCTION_BALANCE_UNVERIFIED"))
          (is (= "blocked" (get report "gate"))))
        (is (= :conflict (code-of #(store/experimental-commit-branch-draft! db "formal-test" draft-id 1))))
        (is (= 2 (:version (store/get-version db "drawing" "formal-test" nil))))
        (let [original (:snapshot saved) moved (assoc-in original ["positions" "junction:j1"] {"x" 200 "y" 300})]
          (is (= :invalid (code-of #(store/experimental-save-branch-geometry! db "formal-test" 2
                                                                             (assoc-in moved ["case" "junctions" 0 "name"] "未经授权修改") "拒绝"))))
          (is (= 2 (:version (store/get-version db "drawing" "formal-test" nil))))
          (let [next (store/experimental-save-branch-geometry! db "formal-test" 2 moved "图面调整")]
            (is (= 3 (:version next)))
            (is (= {"x" 200 "y" 300} (get-in next [:snapshot "positions" "junction:j1"])))
            (is (= original (:snapshot (store/get-version db "drawing" "formal-test" 2))))
            (is (= :conflict (code-of #(store/experimental-save-branch-geometry! db "formal-test" 2 moved "过期"))))
            (let [pid-data (pid/proposals {:version 3 :snapshot moved})
                  with-pid (assoc moved "pid" pid-data)
                  v4 (store/experimental-save-branch-geometry! db "formal-test" 3 with-pid "候选草稿")]
              (is (= 4 (:version v4)))
              (is (= 3 (get-in v4 [:snapshot "pid" "source_version"])))
              (is (= :invalid (code-of #(store/experimental-save-branch-geometry!
                                         db "formal-test" 4 (assoc-in with-pid ["pid" "source_version"] 1) "拒绝改写"))))
              (is (= 4 (:version (store/get-version db "drawing" "formal-test" nil))))))))))))

(deftest branch-version-restore-needs-capability-and-preserves-history
(with-db
(fn [db]
(let [snap (snapshot) events [(apply-event (add-junction))]]
(store/create-asset! db "drawing" "branch-restore" "合成" snap "初始")
(store/create-branch-preview-record! db "branch-restore" 1 "legacy" draft-id "草稿" events)
(let [v2 (store/experimental-commit-branch-draft! db "branch-restore" draft-id 1)
 v3 (store/experimental-save-branch-geometry! db "branch-restore" 2 (assoc-in (:snapshot v2) ["positions" "junction:j1"] {"x" 240 "y" 320}) "位置")]
(is (= :invalid (code-of #(store/restore-version! db "drawing" "branch-restore" 3 2 "旧客户端"))))
(is (= (:snapshot v2) (:snapshot (store/restore-version! db "drawing" "branch-restore" 3 2 "恢复" nil true))))
(is (= :conflict (code-of #(store/restore-version! db "drawing" "branch-restore" 3 1 "过期" nil true))))
(is (= (:snapshot v3) (:snapshot (store/get-version db "drawing" "branch-restore" 3))))
(is (= snap (:snapshot (store/restore-version! db "drawing" "branch-restore" 4 1 "恢复旧版" nil true))))
(is (= (:snapshot v2) (:snapshot (store/restore-version! db "drawing" "branch-restore" 5 2 "恢复支路" nil true))))
(is (= 2 (:restored_from (store/get-version db "drawing" "branch-restore" 6))))
)
)
)
)
)

(deftest branch-book-roundtrip-validates-before-create
(with-db
(fn [db]
(store/create-asset! db "drawing" "branch-book" "合成" (snapshot) "初始")
(store/create-branch-preview-record! db "branch-book" 1 "legacy" draft-id "草稿" [(apply-event (add-junction))])
(let [v2 (store/experimental-commit-branch-draft! db "branch-book" draft-id 1)
 raw (:snapshot v2)
 sheet {"id" "s1" "kind" "pfd" "title" "合成" "drawing_number" "" "revision" "" "scale" "" "date" "" "drawn_by" "" "checked_by" "" "approved_by" "" "description" "" "snapshot" raw}
 book {"schema_version" "1.0.0" "active_id" "s1" "project" {"company" "" "project_name" "" "project_number" "" "client" "" "discipline" ""} "sheets" [sheet]}
 full (assoc raw "drawing_book" book)
 payload {"format" "aspen-drawing-book/v3" "book" book "page_models" {"s1" "m1"}}
 app (web/handler db nil)
 post (fn [uri query data] (app {:request-method :post :uri uri :query-string query :headers {"content-type" "application/json"} :body (java.io.ByteArrayInputStream. (.getBytes (json/write-str data) "UTF-8"))}))]
(is (= 422 (:status (post "/api/drawing-book/validate" nil payload))))
(is (= 422 (:status (post "/api/drawing-book/validate" "branch_model=1" (assoc payload "format" "aspen-drawing-book/v1")))))
(is (= 200 (:status (post "/api/drawing-book/validate" "branch_model=1" payload))))
(is (= 422 (:status (post "/api/drawing-book/validate" "branch_model=1" (assoc-in payload ["book" "sheets" 0 "snapshot" "case" "junctions" 0 "ports"] [])))))
(let [candidate-pid (pid/proposals {:version 2 :snapshot raw})
      with-pid (-> full (assoc "pid" candidate-pid)
                   (assoc-in ["drawing_book" "sheets" 0 "snapshot" "pid"] candidate-pid))
      pid-payload (assoc payload "book" (get with-pid "drawing_book"))]
  (is (= 422 (:status (post "/api/drawing-book/validate" "branch_model=1" pid-payload))))
  (is (= 422 (:status (post "/api/assets/drawing" "branch_model=1" {"name" "禁止丢失历史" "snapshot" with-pid})))))
(is (= 422 (:status (post "/api/assets/drawing" nil {"name" "旧客户端" "snapshot" full}))))
(let [response (post "/api/assets/drawing" "branch_model=1" {"name" "支路导入" "snapshot" full "shared_assignments" {"s1" "m1"}}) body (json/read-str (:body response))] (is (= 201 (:status response))) (is (= full (get body "snapshot"))) (is (= {"s1" "m1"} (get-in body ["shared_model" "page_models"]))))
)
)
)
)

(deftest unknown-future-model-versions-cannot-be-opened-or-downgraded
(with-db
(fn [db]
(let [source (snapshot) future (assoc-in source ["case" "schema_version"] "0.4.0") app (web/handler db nil)]
(is (store/unsupported-model-version? future))
(is (store/branch-snapshot? future))
(is (store/unsupported-model-version? {"case" (get source "case") "drawing_book" {"sheets" [{"snapshot" future}]}}))
(is (not (store/unsupported-model-version? source)))
(store/create-asset! db "drawing" "future-test" "合成" source "初始")
(jdbc/execute! (:datasource db) ["UPDATE asset_versions SET snapshot_json = ? WHERE kind = ? AND asset_id = ? AND version = ?" (json/write-str future) "drawing" "future-test" 1])
(is (= 409 (:status (app {:request-method :get :uri "/api/assets/drawing/future-test"}))))
(is (= 409 (:status (app {:request-method :get :uri "/api/assets/drawing/future-test" :query-string "branch_model=1"}))))
(is (= :invalid (code-of #(store/save-version! db "drawing" "future-test" 1 source "禁止降级"))))
)
)
)
)

(deftest branch-legacy-page-can-become-a-book-with-source-evidence
(with-db
(fn [db]
(let [raw (.getBytes (slurp "fixtures/synthetic/fine-methanol-water.json") "UTF-8")
 sha (apply str (map (fn [b] (format "%02x" (bit-and 255 b))) (.digest (java.security.MessageDigest/getInstance "SHA-256") raw)))
 snap (assoc (snapshot) "input_source" {"sha256" sha "format" "contract-json" "size_bytes" (alength raw)})]
(store/create-asset! db "drawing" "promote" "合成" snap "初始")
(store/archive-input-source! db "promote" 1 "legacy" raw)
(store/create-branch-preview-record! db "promote" 1 "legacy" draft-id "草稿" [(apply-event (add-junction))])
(let [v2 (store/experimental-commit-branch-draft! db "promote" draft-id 1)
 content (:snapshot v2)
 sheet {"id" "sheet-1" "kind" "pfd" "title" "合成" "drawing_number" "" "revision" "" "scale" "" "date" "" "drawn_by" "" "checked_by" "" "approved_by" "" "description" "" "snapshot" content}
 book {"schema_version" "1.0.0" "active_id" "sheet-1" "project" {"company" "" "project_name" "" "project_number" "" "client" "" "discipline" ""} "sheets" [sheet]}
 with-book (assoc content "drawing_book" book)]
(is (= :invalid (code-of #(store/experimental-save-branch-geometry! db "promote" 2 (assoc-in with-book ["case" "junctions" 0 "name"] "篡改") "拒绝"))))
(let [v3 (store/experimental-save-branch-geometry! db "promote" 2 with-book "建立图册") archive (store/get-input-source-evidence db "promote" 3 "sheet-1")] (is (= 3 (:version v3))) (is (= sha (:source_sha256 archive))) (is (= (seq raw) (seq (:source_bytes archive)))) (is (= "j1" (get-in v3 [:snapshot "drawing_book" "sheets" 0 "snapshot" "case" "junctions" 0 "id"]))))
(is (= sha (:source_sha256 (store/get-input-source-evidence db "promote" 2 "legacy"))))
(let [updated (-> with-book (assoc-in ["drawing_book" "project" "project_name"] "合成项目")
                  (assoc-in ["drawing_book" "sheets" 0 "title"] "新图名"))
      saved (store/experimental-save-branch-geometry! db "promote" 3 updated "更新图签")
      tampered (-> updated (assoc-in ["case" "junctions" 0 "name"] "篡改")
                   (assoc-in ["drawing_book" "sheets" 0 "snapshot" "case" "junctions" 0 "name"] "篡改"))]
  (is (= "合成项目" (get-in saved [:snapshot "drawing_book" "project" "project_name"])))
  (is (= "新图名" (get-in saved [:snapshot "drawing_book" "sheets" 0 "title"])))
  (is (= sha (:source_sha256 (store/get-input-source-evidence db "promote" 4 "sheet-1"))))
  (is (= :invalid (code-of #(store/experimental-save-branch-geometry! db "promote" 4 tampered "拒绝工艺篡改")))))
(let [v4 (:snapshot (store/get-version db "drawing" "promote" 4))
      clone (-> (get-in v4 ["drawing_book" "sheets" 0]) (assoc "id" "sheet-2" "title" "另一图页"))
      added (-> v4 (update-in ["drawing_book" "sheets"] conj clone) (assoc-in ["drawing_book" "active_id"] "sheet-2"))
      saved (store/experimental-save-branch-geometry! db "promote" 4 added "添加图页")
      tampered (-> added (assoc-in ["case" "junctions" 0 "name"] "虚构")
                   (assoc-in ["drawing_book" "sheets" 1 "snapshot" "case" "junctions" 0 "name"] "虚构"))
      removed (-> added (assoc-in ["drawing_book" "active_id"] "sheet-1")
                  (update-in ["drawing_book" "sheets"] pop))]
  (is (= 2 (count (get-in saved [:snapshot "drawing_book" "sheets"]))))
  (is (= :invalid (code-of #(store/experimental-save-branch-geometry! db "promote" 5 tampered "拒绝工艺篡改"))))
  (is (= 6 (:version (store/experimental-save-branch-geometry! db "promote" 5 removed "删除图页"))))
  (is (= :invalid (code-of #(store/experimental-save-branch-geometry! db "promote" 6 added "拒绝重复图页 ID")))))
)
)
)
)
)

(deftest branch-shared-pages-preserve-bindings-and-need-client-capability
(with-db
(fn [db]
(let [file-bytes (.getBytes (slurp "fixtures/synthetic/fine-methanol-water.json") "UTF-8")
 sha (apply str (map (fn [v] (format "%02x" (bit-and 255 v))) (.digest (java.security.MessageDigest/getInstance "SHA-256") file-bytes)))
 raw (assoc (snapshot) "input_source" {"sha256" sha "format" "contract-json" "size_bytes" (alength file-bytes)})
 sheet (fn [id] {"id" id "kind" "pfd" "title" id "drawing_number" "" "revision" "" "scale" "" "date" "" "drawn_by" "" "checked_by" "" "approved_by" "" "description" "" "snapshot" raw})
 book {"schema_version" "1.0.0" "active_id" "s1" "project" {"company" "" "project_name" "" "project_number" "" "client" "" "discipline" ""} "sheets" [(sheet "s1") (sheet "s2") (sheet "s3")]}
 snap (assoc raw "drawing_book" book) bindings {"s1" "a" "s2" "a" "s3" "b"}]
(store/create-asset! db "drawing" "shared-pages-branch" "合成" snap "初始" nil bindings)
(store/archive-input-source! db "shared-pages-branch" 1 "s1" file-bytes)
(store/create-branch-preview-record! db "shared-pages-branch" 1 "s1" draft-id "草稿" [(apply-event (add-junction))])
(let [v2 (store/experimental-commit-branch-draft! db "shared-pages-branch" draft-id 1)]
(is (= :invalid (code-of #(store/add-shared-page! db "shared-pages-branch" 2 "s1" "s4" "pid"))))
(let [v3 (store/add-shared-page! db "shared-pages-branch" 2 "s1" "s4" "pid" true)] (is (= "a" (get-in v3 [:shared_model :page_models "s4"]))) (is (= (get-in v2 [:snapshot "case"]) (get-in v3 [:snapshot "case"]))) (is (nil? (get-in v3 [:snapshot "pid"]))) (is (= raw (get-in v3 [:snapshot "drawing_book" "sheets" 2 "snapshot"]))))
(is (= (seq file-bytes) (seq (:source_bytes (store/get-input-source-evidence db "shared-pages-branch" 3 "s4")))))
(is (= :not-found (code-of #(store/get-input-source-evidence db "shared-pages-branch" 3 "s3"))))
(is (= :invalid (code-of #(store/remove-shared-page! db "shared-pages-branch" 3 "s4"))))
(let [v4 (store/remove-shared-page! db "shared-pages-branch" 3 "s4" true)] (is (= bindings (get-in v4 [:shared_model :page_models]))) (is (= (get-in v2 [:snapshot "case"]) (get-in v4 [:snapshot "case"]))) (is (= (:snapshot v2) (:snapshot (store/get-version db "drawing" "shared-pages-branch" 2)))))
(is (= :conflict (code-of #(store/add-shared-page! db "shared-pages-branch" 2 "s1" "s5" "pfd" true))))
)
)
)
)
)

(deftest branch-label-edit-preserves-source-and-needs-client-capability
(with-db
(fn [db]
(let [original (snapshot) events [(apply-event {"action" "change-object-label" "kind" "unit" "id" "column-01" "field" "name" "value" "新塔名称" "reason" "明确命名依据"} {"action" "change-object-label" "kind" "stream" "id" "feed" "field" "name" "value" "新物流名称" "reason" "明确命名依据"} {"action" "change-object-label" "kind" "stream" "id" "feed" "field" "tag" "value" "M-201" "reason" "明确编号依据"})]]
(store/create-asset! db "drawing" "object-label" "合成" original "初始")
(store/create-branch-preview-record! db "object-label" 1 "legacy" draft-id "草稿" events)
(let [record (store/get-branch-preview-record db "object-label" draft-id) app (web/handler db nil)
 uri (str "/api/drawings/object-label/branch-drafts/" draft-id)
 old-client (json/read-str (:body (app {:request-method :get :uri uri :query-string "branch_unit_positions=1"})))
 new-client (json/read-str (:body (app {:request-method :get :uri uri :query-string "branch_unit_positions=1&branch_field_edits=1"})))]
(is (:replay_verified record))
(is (= "1.24.0" (:replay_version record)))
(is (= "新塔名称" (get-in record [:candidate "units" 0 "name"])))
(is (= "新物流名称" (get-in record [:candidate "streams" 0 "name"])))
(is (= "M-201" (get-in record [:candidate "streams" 0 "tag"])))
(is (= (get-in original ["case" "units" 0 "name"]) (json/read-str (get-in record [:candidate "units" 0 "field_provenance" "name" "original_json"]))))
(is (= "manual" (get-in record [:candidate "streams" 0 "field_provenance" "tag" "origin"])))
(is (false? (get old-client "replay_verified")))
(is (true? (get new-client "replay_verified")))
(is (= original (:snapshot (store/get-version db "drawing" "object-label" 1))))
(is (= "新物流名称" (get-in (store/experimental-commit-branch-draft! db "object-label" draft-id 1) [:snapshot "case" "streams" 0 "name"])))
)
)
)
)
)

(deftest branch-label-rejects-invalid-input-and-supports-undo
(let [source (base) change {"action" "change-object-label" "kind" "unit" "id" "column-01" "field" "name" "value" "新名称" "reason" "依据"} event (apply-event change)]
(is (= source (base)))
(is (= (get-in source ["units" 0 "name"]) (get-in (draft/replay source [event {"kind" "undo"}]) [:candidate "units" 0 "name"])))
(is (= "新名称" (get-in (draft/replay source [event {"kind" "undo"} {"kind" "redo"}]) [:candidate "units" 0 "name"])))
(doseq [bad [(assoc change "reason" "") (assoc change "id" "missing") (assoc change "field" "type") (assoc change "value" "\n") (assoc change "value" (apply str (repeat 201 "x")))]] (is (thrown? clojure.lang.ExceptionInfo (draft/replay source [(apply-event bad)]))))
(let [duplicate {"action" "change-object-label" "kind" "stream" "id" "feed" "field" "tag" "value" (get-in source ["streams" 1 "tag"]) "reason" "测试"}] (is (thrown? clojure.lang.ExceptionInfo (draft/replay source [(apply-event duplicate)]))))
)
)

(deftest replay-version-114-remains-compatible
(with-db
(fn [db]
(store/create-asset! db "drawing" "old114" "合成" (snapshot) "初始")
(with-redefs [draft/replay-version "1.14.0"] (store/create-branch-preview-record! db "old114" 1 "legacy" draft-id "旧草稿" [(apply-event (add-junction))]))
(let [record (store/get-branch-preview-record db "old114" draft-id)] (is (:replay_verified record)) (is (= "1.14.0" (:replay_version record))) (is (= "1.24.0" (:current_replay_version record))))
)
)
)

(deftest branch-label-edit-follows-explicit-shared-model-binding
(with-db
(fn [db]
(let [raw (snapshot)
 sheet (fn [id] {"id" id "kind" "pfd" "title" id "drawing_number" "" "revision" "" "scale" "" "date" "" "drawn_by" "" "checked_by" "" "approved_by" "" "description" "" "snapshot" raw})
 book {"schema_version" "1.0.0" "active_id" "s1" "project" {"company" "" "project_name" "" "project_number" "" "client" "" "discipline" ""} "sheets" [(sheet "s1") (sheet "s2") (sheet "s3")]}
 snap (assoc raw "drawing_book" book) bindings {"s1" "a" "s2" "a" "s3" "b"}]
(store/create-asset! db "drawing" "shared-label" "合成" snap "初始" nil bindings)
(store/create-branch-preview-record! db "shared-label" 1 "s1" draft-id "草稿" [(apply-event {"action" "change-object-label" "kind" "unit" "id" "column-01" "field" "name" "value" "新塔" "reason" "shared-label-source"} {"action" "change-stream-boundary" "id" "feed" "value" {"side" "from" "material" "共享原料"} "reason" "共享边界依据"})])
(let [v2 (store/experimental-commit-branch-draft! db "shared-label" draft-id 1)]
(is (= "新塔" (get-in v2 [:snapshot "drawing_book" "sheets" 0 "snapshot" "case" "units" 0 "name"])))
(is (= "新塔" (get-in v2 [:snapshot "drawing_book" "sheets" 1 "snapshot" "case" "units" 0 "name"])))
(is (= {"side" "from" "material" "共享原料"} (get-in v2 [:snapshot "drawing_book" "sheets" 0 "snapshot" "case" "streams" 0 "boundary"])))
(is (= {"side" "from" "material" "共享原料"} (get-in v2 [:snapshot "drawing_book" "sheets" 1 "snapshot" "case" "streams" 0 "boundary"])))
(is (= raw (get-in v2 [:snapshot "drawing_book" "sheets" 2 "snapshot"])))
(is (= bindings (get-in v2 [:shared_model :page_models])))
(is (= snap (:snapshot (store/get-version db "drawing" "shared-label" 1))))
(is (= "shared-label-source" (get-in v2 [:snapshot "drawing_book" "sheets" 1 "snapshot" "case" "units" 0 "field_provenance" "name" "source_reference"])))
)
)
)
)
)

(deftest branch-boundary-description-preserves-source-and-needs-capability
(with-db
(fn [db]
(let [original (snapshot) value {"side" "from" "material" "甲醇进料" "location" "上游罐" "area" "ISBL"}
 action {"action" "change-stream-boundary" "id" "feed" "value" value "reason" "来源依据"}]
(store/create-asset! db "drawing" "boundary-branch" "合成" original "初始")
(store/create-branch-preview-record! db "boundary-branch" 1 "legacy" draft-id "草稿" [(apply-event action)])
(let [record (store/get-branch-preview-record db "boundary-branch" draft-id) app (web/handler db nil)
 uri (str "/api/drawings/boundary-branch/branch-drafts/" draft-id)
 old-client (json/read-str (:body (app {:request-method :get :uri uri :query-string "branch_unit_positions=1&branch_field_edits=1"})))
 new-client (json/read-str (:body (app {:request-method :get :uri uri :query-string "branch_unit_positions=1&branch_field_edits=1&branch_boundary_edits=1"})))]
(is (:replay_verified record))
(is (= "1.24.0" (:replay_version record)))
(is (= value (get-in record [:candidate "streams" 0 "boundary"])))
(is (= (get-in original ["case" "streams" 0 "boundary"]) (json/read-str (get-in record [:candidate "streams" 0 "field_provenance" "boundary" "original_json"]))))
(is (= "来源依据" (get-in record [:candidate "streams" 0 "field_provenance" "boundary" "source_reference"])))
(is (false? (get old-client "replay_verified")))
(is (true? (get new-client "replay_verified")))
(is (= original (:snapshot (store/get-version db "drawing" "boundary-branch" 1))))
(is (= value (get-in (store/experimental-commit-branch-draft! db "boundary-branch" draft-id 1) [:snapshot "case" "streams" 0 "boundary"])))
)
)
)
)
)

(deftest branch-boundary-rejects-ambiguous-input-and-supports-undo
(let [source (base) value {"side" "from" "material" "甲醇进料" "location" "上游罐" "area" "ISBL"}
 action {"action" "change-stream-boundary" "id" "feed" "value" value "reason" "来源依据"} event (apply-event action)]
(is (= value (get-in (draft/replay source [event]) [:candidate "streams" 0 "boundary"])))
(is (= (get-in source ["streams" 0 "boundary"]) (get-in (draft/replay source [event {"kind" "undo"}]) [:candidate "streams" 0 "boundary"])))
(doseq [bad [(assoc action "id" "missing") (assoc action "reason" "") (assoc-in action ["value" "side"] "to") (assoc-in action ["value" "area"] "BAD") (assoc-in action ["value" "material"] "\n") (assoc-in action ["value" "extra"] true) (assoc action "id" "reflux")]] (is (thrown? clojure.lang.ExceptionInfo (draft/replay source [(apply-event bad)]))))
(let [clear {"action" "change-stream-boundary" "id" "feed" "value" nil "reason" "清除依据"} result (draft/replay source [event (apply-event clear)])] (is (nil? (get-in result [:candidate "streams" 0 "boundary"]))) (is (= (get-in source ["streams" 0 "boundary"]) (json/read-str (get-in result [:candidate "streams" 0 "field_provenance" "boundary" "original_json"])))))
)
)

(deftest replay-version-115-remains-compatible
(with-db
(fn [db]
(store/create-asset! db "drawing" "old115" "合成" (snapshot) "初始")
(with-redefs [draft/replay-version "1.15.0"] (store/create-branch-preview-record! db "old115" 1 "legacy" draft-id "旧草稿" [(apply-event (add-junction))]))
(let [record (store/get-branch-preview-record db "old115" draft-id)] (is (:replay_verified record)) (is (= "1.15.0" (:replay_version record))) (is (= "1.24.0" (:current_replay_version record))))
)
)
)

(deftest branch-boundary-and-reconnection-are-explicit-and-orderable
(let [source (base) add (add-junction)
 set-old {"action" "change-stream-boundary" "id" "feed" "value" {"side" "from" "material" "原料"} "reason" "依据"}
 clear {"action" "change-stream-boundary" "id" "feed" "value" nil "reason" "接入前清除"}
 connect {"action" "reconnect" "stream_id" "feed" "side" "from" "endpoint" {"junction_id" "j1" "port_id" "out"} "reason" "明确接入"}
 disconnect {"action" "reconnect" "stream_id" "feed" "side" "from" "endpoint" nil "reason" "明确界外"}
 set-new {"action" "change-stream-boundary" "id" "feed" "value" {"side" "from" "material" "新原料"} "reason" "新依据"}
 connected (draft/replay source [(apply-event add set-old) (apply-event clear connect)])
 restored (draft/replay source [(apply-event add set-old) (apply-event clear connect) (apply-event disconnect set-new)])]
(is (nil? (get-in connected [:candidate "streams" 0 "boundary"])))
(is (= {"junction_id" "j1" "port_id" "out"} (get-in connected [:candidate "streams" 0 "from"])))
(is (= nil (get-in restored [:candidate "streams" 0 "from"])))
(is (= {"side" "from" "material" "新原料"} (get-in restored [:candidate "streams" 0 "boundary"])))
(is (= (get-in source ["streams" 0 "boundary"]) (json/read-str (get-in restored [:candidate "streams" 0 "field_provenance" "boundary" "original_json"]))))
)
)

(deftest branch-add-unit-needs-explicit-ports-and-reserves-identity
(let [source (base) unit (added-unit) event (apply-event {"action" "add-unit" "unit" unit}) result (draft/replay source [event])]
(is (= unit (last (get-in result [:candidate "units"]))))
(is (some #{"unit-new"} (:reserved_units result)))
(is (= source (base)))
(is (nil? (some #(when (= "unit-new" (get % "id")) %) (get-in (draft/replay source [event {"kind" "undo"}]) [:candidate "units"]))))
(is (= unit (last (get-in (draft/replay source [event {"kind" "undo"} {"kind" "redo"}]) [:candidate "units"]))))
(is (thrown? clojure.lang.ExceptionInfo (draft/replay source [event {"kind" "undo"} event])))
(is (thrown? clojure.lang.ExceptionInfo (draft/replay source [(apply-event {"action" "add-unit" "unit" (assoc unit "id" "COLUMN-01")})])))
(is (thrown? clojure.lang.ExceptionInfo (draft/replay source [(apply-event {"action" "add-unit" "unit" (update unit "field_provenance" dissoc "type")})])))
(is (thrown? clojure.lang.ExceptionInfo (draft/replay source [(apply-event {"action" "add-unit" "unit" (assoc unit "ports" [])})])))
(is (thrown? clojure.lang.ExceptionInfo (draft/replay source [(apply-event {"action" "add-unit" "unit" (update-in unit ["ports" 0] dissoc "field_provenance")})])))
)
)

(deftest branch-add-unit-is-versioned-and-needs-client-capability
(with-db
(fn [db]
(let [original (snapshot)]
(store/create-asset! db "drawing" "unit-add-branch" "合成" original "初始")
(store/create-branch-preview-record! db "unit-add-branch" 1 "legacy" draft-id "草稿" [(apply-event {"action" "add-unit" "unit" (added-unit)})])
(let [record (store/get-branch-preview-record db "unit-add-branch" draft-id) report (store/get-branch-application-preview db "unit-add-branch" draft-id)
 app (web/handler db nil) uri (str "/api/drawings/unit-add-branch/branch-drafts/" draft-id)
 old-client (json/read-str (:body (app {:request-method :get :uri uri :query-string "branch_unit_positions=1&branch_field_edits=1&branch_boundary_edits=1"})))
 new-client (json/read-str (:body (app {:request-method :get :uri uri :query-string "branch_unit_positions=1&branch_field_edits=1&branch_boundary_edits=1&branch_unit_edits=1"})))]
(is (:replay_verified record))
(is (= "1.24.0" (:replay_version record)))
(is (false? (get old-client "replay_verified")))
(is (true? (get new-client "replay_verified")))
(is (true? (get-in report [:history_precheck :complete])))
(is (= 0 (get-in report [:history_precheck :unit_conflict_count])))
(is (= 1 (get-in report [:history_precheck :checked_unit_count])))
(is (= (added-unit) (last (get-in (store/experimental-commit-branch-draft! db "unit-add-branch" draft-id 1) [:snapshot "case" "units"]))))
(is (= original (:snapshot (store/get-version db "drawing" "unit-add-branch" 1))))
)
)
)
)
)

(deftest branch-add-unit-refuses-historical-identity-reuse
(with-db
(fn [db]
(let [original (snapshot) earlier (update-in original ["case" "units"] conj (added-unit))]
(store/create-asset! db "drawing" "unit-history" "合成" earlier "初始")
(store/save-version! db "drawing" "unit-history" 1 original "移除历史设备")
(store/create-branch-preview-record! db "unit-history" 2 "legacy" draft-id "草稿" [(apply-event {"action" "add-unit" "unit" (added-unit)})])
(let [report (store/get-branch-application-preview db "unit-history" draft-id)] (is (= "conflict" (get-in report [:history_precheck :status]))) (is (= 1 (get-in report [:history_precheck :unit_conflict_count]))))
(is (= :invalid (code-of #(store/experimental-commit-branch-draft! db "unit-history" draft-id 2))))
(is (= 2 (:version (store/get-version db "drawing" "unit-history" nil))))
)
)
)
)

(deftest remove-unit-requires-detachment-and-retains-identity-and-history
  (let [source (base) unit (added-unit)
        add (apply-event {"action" "add-unit" "unit" unit})
        remove (apply-event {"action" "remove-unit" "id" "unit-new" "reason" "合成删除依据"})
        move {"kind" "move-unit" "unit_id" "unit-new" "x" 120 "y" 230}
        result (draft/replay source [add move remove])]
    (is (nil? (some #(when (= "unit-new" (get % "id")) %) (get-in result [:candidate "units"]))))
    (is (nil? (get-in result [:unit_positions "unit-new"])))
    (is (= unit (get-in result [:changes 1 :before])))
    (is (= {"x" 120 "y" 230} (get-in (draft/replay source [add move remove {"kind" "undo"}]) [:unit_positions "unit-new"])))
    (is (nil? (get-in (draft/replay source [add move remove {"kind" "undo"} {"kind" "redo"}]) [:unit_positions "unit-new"])))
    (is (thrown? clojure.lang.ExceptionInfo (draft/replay source [add remove add])))
    (is (thrown? clojure.lang.ExceptionInfo (draft/replay source [(apply-event {"action" "remove-unit" "id" "column-01" "reason" "仍连接物流"})])))
    (is (thrown? clojure.lang.ExceptionInfo (draft/replay source [add (apply-event {"action" "remove-unit" "id" "unit-new" "reason" ""})])))))

(deftest remove-unit-clears-saved-position-and-requires-new-client
  (with-db
    (fn [db]
      (let [original (-> (snapshot) (update-in ["case" "units"] conj (added-unit))
                         (assoc-in ["positions" "unit:unit-new"] {"x" 120 "y" 230}))
            event (apply-event {"action" "remove-unit" "id" "unit-new" "reason" "合成删除依据"})]
        (store/create-asset! db "drawing" "unit-remove-branch" "合成" original "初始")
        (store/create-branch-preview-record! db "unit-remove-branch" 1 "legacy" draft-id "删除设备" [event])
        (let [app (web/handler db nil) uri (str "/api/drawings/unit-remove-branch/branch-drafts/" draft-id)
              old (json/read-str (:body (app {:request-method :get :uri uri :query-string "branch_unit_positions=1&branch_field_edits=1&branch_boundary_edits=1&branch_unit_edits=1"})))
              new (json/read-str (:body (app {:request-method :get :uri uri :query-string "branch_unit_positions=1&branch_field_edits=1&branch_boundary_edits=1&branch_unit_edits=1&branch_unit_removal=1"})))
              report (store/get-branch-application-preview db "unit-remove-branch" draft-id)]
          (is (false? (get old "replay_verified")))
          (is (true? (get new "replay_verified")))
          (is (:available report))
          (is (= ["unit:unit-new"] (get-in report [:affected_pages 0 :cleared_node_positions])))
          (let [v2 (store/experimental-commit-branch-draft! db "unit-remove-branch" draft-id 1)]
            (is (nil? (get-in v2 [:snapshot "positions" "unit:unit-new"])))
            (is (= original (:snapshot (store/get-version db "drawing" "unit-remove-branch" 1))))))))))

(deftest removal-cleans-each-explicitly-shared-page-only
  (with-db (fn [db]
    (let [raw (update-in (snapshot) ["case" "units"] conj (added-unit))
          page (fn [id x] {"id" id "kind" "pfd" "title" id "drawing_number" "" "revision" "" "scale" "" "date" ""
                           "drawn_by" "" "checked_by" "" "approved_by" "" "description" ""
                           "snapshot" (assoc-in raw ["positions" "unit:unit-new"] {"x" x "y" 100})})
          pages [(page "s1" 100) (page "s2" 300) (page "s3" 500)]
          book {"schema_version" "1.0.0" "active_id" "s1" "project" {"company" "" "project_name" "" "project_number" "" "client" "" "discipline" ""} "sheets" pages}
          snap (assoc (get (first pages) "snapshot") "drawing_book" book)
          binding {"s1" "a" "s2" "a" "s3" "b"}]
      (store/create-asset! db "drawing" "unit-remove-shared" "合成" snap "初始" nil binding)
      (store/create-branch-preview-record! db "unit-remove-shared" 1 "s1" draft-id "草稿"
        [(apply-event {"action" "remove-unit" "id" "unit-new" "reason" "删除依据"})])
      (let [report (store/get-branch-application-preview db "unit-remove-shared" draft-id)
            v2 (store/experimental-commit-branch-draft! db "unit-remove-shared" draft-id 1)
            result (get-in v2 [:snapshot "drawing_book" "sheets"])]
        (is (= 2 (count (:affected_pages report))))
        (is (every? #(= ["unit:unit-new"] (:cleared_node_positions %)) (:affected_pages report)))
        (is (nil? (get-in result [0 "snapshot" "positions" "unit:unit-new"])))
        (is (nil? (get-in result [1 "snapshot" "positions" "unit:unit-new"])))
        (is (= (get (nth pages 2) "snapshot") (get-in result [2 "snapshot"])))
        (is (= snap (:snapshot (store/get-version db "drawing" "unit-remove-shared" 1)))))))))

(deftest unit-port-edit-requires-explicit-basis-and-preserves-identity
  (let [source (base)
        add (apply-event {"action" "add-unit-port" "unit_id" "column-01" "port" {"id" "extra" "direction" "in" "side" "left"} "reason" "明确端口依据"})
        change (apply-event {"action" "change-unit-port" "unit_id" "column-01" "id" "extra" "direction" "out" "side" "right" "reason" "明确位置依据"})
        remove (apply-event {"action" "remove-unit-port" "unit_id" "column-01" "id" "extra" "reason" "明确删除依据"})
        result (draft/replay source [add change])
        port (first (filter #(= "extra" (get % "id")) (get-in result [:candidate "units" 0 "ports"])))]
    (is (= "out" (get port "direction"))) (is (= "right" (get port "side")))
    (is (= "left" (json/read-str (get-in port ["field_provenance" "side" "original_json"]))))
    (is (= "明确端口依据" (get-in port ["field_provenance" "side" "original_source_reference"])))
    (is (= "明确位置依据" (get-in port ["field_provenance" "side" "source_reference"])))
    (is (some #{"extra"} (get-in result [:reserved_unit_ports "column-01"])))
    (is (nil? (some #(when (= "extra" (get % "id")) %) (get-in (draft/replay source [add change remove]) [:candidate "units" 0 "ports"]))))
    (is (thrown? clojure.lang.ExceptionInfo (draft/replay source [add remove add])))
    (is (thrown? clojure.lang.ExceptionInfo (draft/replay source [add {"kind" "undo"} add])))
    (is (thrown? clojure.lang.ExceptionInfo (draft/replay source [(apply-event {"action" "remove-unit-port" "unit_id" "column-01" "id" "feed" "reason" "连接中"})])))
    (is (thrown? clojure.lang.ExceptionInfo (draft/replay source [(apply-event {"action" "change-unit-port" "unit_id" "column-01" "id" "feed" "direction" "out" "side" "right" "reason" "连接中"})])))
    (is (thrown? clojure.lang.ExceptionInfo (draft/replay source [(apply-event {"action" "add-unit-port" "unit_id" "column-01" "port" {"id" "extra" "direction" "in" "side" "left"} "reason" ""})])))))

(deftest unit-port-edit-versions-and-client-capability
(with-db
(fn [db]
(let [original (snapshot) add (apply-event {"action" "add-unit-port" "unit_id" "column-01" "port" {"id" "extra" "direction" "in" "side" "left"} "reason" "端口依据"})]
(store/create-asset! db "drawing" "unit-port-add" "合成" original "初始")
(store/create-branch-preview-record! db "unit-port-add" 1 "legacy" draft-id "草稿" [add])
(let [app (web/handler db nil) uri (str "/api/drawings/unit-port-add/branch-drafts/" draft-id) older (json/read-str (:body (app {:request-method :get :uri uri :query-string "branch_unit_positions=1&branch_field_edits=1&branch_boundary_edits=1&branch_unit_edits=1&branch_unit_removal=1"}))) newer (json/read-str (:body (app {:request-method :get :uri uri :query-string "branch_unit_positions=1&branch_field_edits=1&branch_boundary_edits=1&branch_unit_edits=1&branch_unit_removal=1&branch_unit_ports=1"}))) report (store/get-branch-application-preview db "unit-port-add" draft-id)]
(is (false? (get older "replay_verified")))
(is (true? (get newer "replay_verified")))
(is (= 1 (get-in report [:history_precheck :checked_unit_port_count])))
(is (= 0 (get-in report [:history_precheck :unit_port_conflict_count])))
(let [v2 (store/experimental-commit-branch-draft! db "unit-port-add" draft-id 1)]
(is (some #(= "extra" (get % "id")) (get-in v2 [:snapshot "case" "units" 0 "ports"])))
(is (= original (:snapshot (store/get-version db "drawing" "unit-port-add" 1))))))))))

(deftest unit-port-historical-id-cannot-be-reused
  (with-db (fn [db]
    (let [original (snapshot) port {"id" "extra" "direction" "in" "side" "left"}
          earlier (update-in original ["case" "units" 0 "ports"] conj port)]
      (store/create-asset! db "drawing" "unit-port-history" "合成" earlier "初始")
      (store/save-version! db "drawing" "unit-port-history" 1 original "移除端口")
      (store/create-branch-preview-record! db "unit-port-history" 2 "legacy" draft-id "草稿"
        [(apply-event {"action" "add-unit-port" "unit_id" "column-01" "port" {"id" "EXTRA" "direction" "in" "side" "left"} "reason" "依据"})])
      (let [report (store/get-branch-application-preview db "unit-port-history" draft-id)]
        (is (= "conflict" (get-in report [:history_precheck :status])))
        (is (= 1 (get-in report [:history_precheck :unit_port_conflict_count]))))
      (is (= :invalid (code-of #(store/experimental-commit-branch-draft! db "unit-port-history" draft-id 2))))))))

(deftest branch-unit-design-values-require-basis-and-support-undo
(let [source (base) first-event (apply-event {"action" "change-unit-design-condition" "id" "column-01" "field" "temperature_k" "value" 450 "reason" "明确依据"}) second-event (apply-event {"action" "change-unit-design-condition" "id" "column-01" "field" "temperature_k" "value" 500 "reason" "修订依据"}) clear-event (apply-event {"action" "change-unit-design-condition" "id" "column-01" "field" "temperature_k" "value" nil "reason" "清除依据"}) result (draft/replay source [first-event second-event])]
(is (= 500 (get-in result [:candidate "units" 0 "design_conditions" "temperature_k" "value"])))
(is (= {"value" 450 "source_reference" "明确依据"} (get-in result [:changes 1 :before])))
(is (= "修订依据" (get-in result [:candidate "units" 0 "design_conditions" "temperature_k" "source_reference"])))
(is (nil? (get-in (draft/replay source [first-event second-event clear-event]) [:candidate "units" 0 "design_conditions"])))
(is (= 500 (get-in (draft/replay source [first-event second-event clear-event {"kind" "undo"}]) [:candidate "units" 0 "design_conditions" "temperature_k" "value"])))
(is (thrown? clojure.lang.ExceptionInfo (draft/replay source [(apply-event {"action" "change-unit-design-condition" "id" "column-01" "field" "temperature_k" "value" 0 "reason" "明确依据"})])))
(is (thrown? clojure.lang.ExceptionInfo (draft/replay source [(apply-event {"action" "change-unit-design-condition" "id" "column-01" "field" "temperature_k" "value" 450 "reason" ""})])))
(is (thrown? clojure.lang.ExceptionInfo (draft/replay source [(apply-event {"action" "change-unit-design-condition" "id" "column-01" "field" "unknown" "value" 450 "reason" "依据"})])))))

(deftest branch-unit-design-saved-version-and-equipment-table-agree
(with-db
(fn [db]
(let [original (assoc-in (snapshot) ["case" "units" 0 "design_conditions" "temperature_k"] {"value" 420 "source_reference" "原设计依据"}) event (apply-event {"action" "change-unit-design-condition" "id" "column-01" "field" "temperature_k" "value" 460 "reason" "新设计依据"})]
(store/create-asset! db "drawing" "unit-design" "合成" original "初始")
(store/create-branch-preview-record! db "unit-design" 1 "legacy" draft-id "草稿" [event])
(let [record (store/get-branch-preview-record db "unit-design" draft-id) app (web/handler db nil) uri (str "/api/drawings/unit-design/branch-drafts/" draft-id) older (json/read-str (:body (app {:request-method :get :uri uri :query-string "branch_unit_positions=1&branch_field_edits=1&branch_boundary_edits=1&branch_unit_edits=1&branch_unit_removal=1&branch_unit_ports=1"}))) newer (json/read-str (:body (app {:request-method :get :uri uri :query-string "branch_unit_positions=1&branch_field_edits=1&branch_boundary_edits=1&branch_unit_edits=1&branch_unit_removal=1&branch_unit_ports=1&branch_unit_design=1"})))]
(is (= {"value" 420 "source_reference" "原设计依据"} (get-in record [:changes 0 :before])))
(is (false? (get older "replay_verified")))
(is (true? (get newer "replay_verified")))
(let [v2 (store/experimental-commit-branch-draft! db "unit-design" draft-id 1) tables (json/read-str (:body (app {:request-method :get :uri "/api/drawings/unit-design/versions/2/tables"})))]
(is (= 460 (get-in v2 [:snapshot "case" "units" 0 "design_conditions" "temperature_k" "value"])))
(is (= 460 (get-in tables ["equipment" "rows" 0 "design_temperature_k"])))
(is (= "新设计依据" (get-in tables ["equipment" "rows" 0 "design_temperature_source"])))
(is (= original (:snapshot (store/get-version db "drawing" "unit-design" 1))))))))))

(deftest branch-page-rules-replay-and-reject-invalid-edits
(let [source (base) enable (apply-event {"action" "change-drawing-rule" "field" "require_stream_tags" "value" true "reason" "规则依据"}) disable (apply-event {"action" "change-drawing-rule" "field" "require_stream_tags" "value" false "reason" "规则依据"}) clear (apply-event {"action" "change-drawing-rule" "field" "require_stream_tags" "value" nil "reason" "规则依据"}) basis (apply-event {"action" "change-drawing-rule" "field" "basis" "value" "项目依据" "reason" "规则依据"}) result (draft/replay source [enable basis])]
(is (true? (get-in result [:candidate "drawing_rules" "require_stream_tags"])))
(is (= "项目依据" (get-in result [:candidate "drawing_rules" "basis"])))
(is (false? (get-in (draft/replay source [enable disable]) [:candidate "drawing_rules" "require_stream_tags"])))
(is (nil? (get-in (draft/replay source [enable clear]) [:candidate "drawing_rules"])))
(is (true? (get-in (draft/replay source [enable clear {"kind" "undo"}]) [:candidate "drawing_rules" "require_stream_tags"])))
(is (thrown? clojure.lang.ExceptionInfo (draft/replay source [(apply-event {"action" "change-drawing-rule" "field" "require_stream_tags" "value" true "reason" ""})])))
(is (thrown? clojure.lang.ExceptionInfo (draft/replay source [(apply-event {"action" "change-drawing-rule" "field" "invalid" "value" true "reason" "规则依据"})])))
(is (thrown? clojure.lang.ExceptionInfo (draft/replay source [(apply-event {"action" "change-drawing-rule" "field" "require_stream_tags" "value" "yes" "reason" "规则依据"})])))))

(deftest branch-page-rule-drives-frozen-evidence-and-client-gate
(with-db
(fn [db]
(let [original (snapshot) e (apply-event {"action" "change-drawing-rule" "field" "require_stream_tags" "value" true "reason" "规则依据"})]
(store/create-asset! db "drawing" "branch-rule" "合成" original "初始")
(store/create-branch-preview-record! db "branch-rule" 1 "legacy" draft-id "草稿" [e])
(let [app (web/handler db nil) uri (str "/api/drawings/branch-rule/branch-drafts/" draft-id) older (json/read-str (:body (app {:request-method :get :uri uri :query-string "branch_unit_positions=1&branch_field_edits=1&branch_boundary_edits=1&branch_unit_edits=1&branch_unit_removal=1&branch_unit_ports=1&branch_unit_design=1"}))) newer (json/read-str (:body (app {:request-method :get :uri uri :query-string "branch_unit_positions=1&branch_field_edits=1&branch_boundary_edits=1&branch_unit_edits=1&branch_unit_removal=1&branch_unit_ports=1&branch_unit_design=1&branch_drawing_rules=1"})))]
(is (false? (get older "replay_verified")))
(is (true? (get newer "replay_verified")))
(let [v2 (store/experimental-commit-branch-draft! db "branch-rule" draft-id 1) basis (store/get-drawing-evidence db "branch-rule" 2)]
(is (true? (get-in v2 [:snapshot "case" "drawing_rules" "require_stream_tags"])))
(is (some #(and (= "STREAM_TAG_PENDING" (get % "code")) (= "blocker" (get % "severity"))) (get-in basis [:evidence "pages" 0 "issues"])))
(is (false? (:reconstructed basis)))
(is (= original (:snapshot (store/get-version db "drawing" "branch-rule" 1))))))))))

(deftest branch-rule-remains-local-to-explicit-page
(with-db
(fn [db]
(let [raw (snapshot) sheet (fn [id] {"id" id "kind" "pfd" "title" id "drawing_number" "" "revision" "" "scale" "" "date" "" "drawn_by" "" "checked_by" "" "approved_by" "" "description" "" "snapshot" raw}) book {"schema_version" "1.0.0" "active_id" "s1" "project" {"company" "" "project_name" "" "project_number" "" "client" "" "discipline" ""} "sheets" [(sheet "s1") (sheet "s2") (sheet "s3")]} snap (assoc raw "drawing_book" book) bindings {"s1" "a" "s2" "a" "s3" "b"}]
(store/create-asset! db "drawing" "branch-rule-shared" "合成" snap "初始" nil bindings)
(store/create-branch-preview-record! db "branch-rule-shared" 1 "s1" draft-id "草稿" [(apply-event {"action" "change-drawing-rule" "field" "require_stream_tags" "value" true "reason" "规则依据"})])
(let [v2 (store/experimental-commit-branch-draft! db "branch-rule-shared" draft-id 1) sheets (get-in v2 [:snapshot "drawing_book" "sheets"])]
(is (true? (get-in sheets [0 "snapshot" "case" "drawing_rules" "require_stream_tags"])))
(is (nil? (get-in sheets [1 "snapshot" "case" "drawing_rules" "require_stream_tags"])))
(is (= raw (get-in sheets [2 "snapshot"])))
(is (= snap (:snapshot (store/get-version db "drawing" "branch-rule-shared" 1)))))))))

(deftest replay-version-120-remains-compatible
(with-db
(fn [db]
(store/create-asset! db "drawing" "old120" "合成" (snapshot) "初始")
(with-redefs [draft/replay-version "1.20.0"] (store/create-branch-preview-record! db "old120" 1 "legacy" draft-id "旧草稿" [(apply-event {"action" "change-unit-design-condition" "id" "column-01" "field" "temperature_k" "value" 450 "reason" "依据"})]))
(let [record (store/get-branch-preview-record db "old120" draft-id)]
(is (:replay_verified record))
(is (= "1.20.0" (:replay_version record)))
(is (= "1.24.0" (:current_replay_version record)))))))

(deftest replay-version-119-remains-compatible
(with-db
(fn [db]
(store/create-asset! db "drawing" "old119" "合成" (snapshot) "初始")
(with-redefs [draft/replay-version "1.19.0"] (store/create-branch-preview-record! db "old119" 1 "legacy" draft-id "旧草稿" [(apply-event {"action" "add-unit-port" "unit_id" "column-01" "port" {"id" "extra" "direction" "in" "side" "left"} "reason" "依据"})]))
(let [record (store/get-branch-preview-record db "old119" draft-id)]
(is (:replay_verified record))
(is (= "1.19.0" (:replay_version record)))
(is (= "1.24.0" (:current_replay_version record)))))))

(deftest replay-version-118-remains-compatible
  (with-db (fn [db]
    (let [original (update-in (snapshot) ["case" "units"] conj (added-unit))]
      (store/create-asset! db "drawing" "old118" "合成" original "初始")
      (with-redefs [draft/replay-version "1.18.0"]
        (store/create-branch-preview-record! db "old118" 1 "legacy" draft-id "旧草稿"
          [(apply-event {"action" "remove-unit" "id" "unit-new" "reason" "依据"})]))
      (let [record (store/get-branch-preview-record db "old118" draft-id)]
        (is (:replay_verified record)) (is (= "1.18.0" (:replay_version record))) (is (= "1.24.0" (:current_replay_version record))))))))

(deftest replay-version-117-remains-compatible
  (with-db (fn [db]
    (store/create-asset! db "drawing" "old117" "合成" (snapshot) "初始")
    (with-redefs [draft/replay-version "1.17.0"]
      (store/create-branch-preview-record! db "old117" 1 "legacy" draft-id "旧草稿" [(apply-event {"action" "add-unit" "unit" (added-unit)})]))
    (let [record (store/get-branch-preview-record db "old117" draft-id)]
      (is (:replay_verified record)) (is (= "1.17.0" (:replay_version record))) (is (= "1.24.0" (:current_replay_version record)))))))

(deftest replay-version-116-remains-compatible
(with-db
(fn [db]
(store/create-asset! db "drawing" "old116" "合成" (snapshot) "初始")
(with-redefs [draft/replay-version "1.16.0"] (store/create-branch-preview-record! db "old116" 1 "legacy" draft-id "旧草稿" [(apply-event (add-junction))]))
(let [record (store/get-branch-preview-record db "old116" draft-id)] (is (:replay_verified record)) (is (= "1.16.0" (:replay_version record))) (is (= "1.24.0" (:current_replay_version record))))
)
)
)

(deftest experimental-formal-branch-can-be-edited-again-without-reusing-identity
  (with-db (fn [db]
    (let [snap (snapshot) add [(apply-event (add-junction))]]
      (store/create-asset! db "drawing" "branch-again" "合成" snap "初始")
      (store/create-branch-preview-record! db "branch-again" 1 "legacy" draft-id "首次" add)
      (let [v2 (store/experimental-commit-branch-draft! db "branch-again" draft-id 1)
            edits [(apply-event {"action" "rename-junction" "id" "j1" "name" "新名称" "reason" "明确依据"})]
            record (store/create-branch-preview-record! db "branch-again" 2 "legacy" second-id "再次编辑" edits)
            v3 (store/experimental-commit-branch-draft! db "branch-again" second-id 2)]
        (is (= "j1" (get-in record [:candidate "junctions" 0 "id"])))
        (is (= "新名称" (get-in v3 [:snapshot "case" "junctions" 0 "name"])))
        (is (= "合成连接点" (get-in v2 [:snapshot "case" "junctions" 0 "name"])))
        (is (= (:snapshot v2) (:snapshot (store/get-version db "drawing" "branch-again" 2))))
        (is (thrown? clojure.lang.ExceptionInfo
                     (draft/replay (get-in v2 [:snapshot "case"]) [(apply-event {"action" "remove-junction" "id" "j1" "reason" "合成"})
                                                                  (apply-event (add-junction))]))))))))

(deftest experimental-shared-branch-commit-is-atomic-and-scoped
  (with-db (fn [db]
    (let [raw (snapshot)
          sheet (fn [id] {"id" id "kind" "pfd" "title" id "drawing_number" "" "revision" "" "scale" "" "date" ""
                          "drawn_by" "" "checked_by" "" "approved_by" "" "description" "" "snapshot" raw})
          book {"schema_version" "1.0.0" "active_id" "s1"
                "project" {"company" "" "project_name" "" "project_number" "" "client" "" "discipline" ""}
                "sheets" [(sheet "s1") (sheet "s2") (sheet "s3")]}
          snap (assoc raw "drawing_book" book)
          bindings {"s1" "a" "s2" "a" "s3" "b"}
          events [(apply-event (add-junction)) {"kind" "move-unit" "unit_id" "column-01" "x" 321 "y" 456}]]
      (store/create-asset! db "drawing" "shared-formal" "合成" snap "初始" nil bindings)
      (store/create-branch-preview-record! db "shared-formal" 1 "s1" draft-id "草稿" events)
      (let [saved (store/experimental-commit-branch-draft! db "shared-formal" draft-id 1)
            sheets (get-in saved [:snapshot "drawing_book" "sheets"]) ]
        (is (= 2 (:version saved)))
        (is (= bindings (get-in saved [:shared_model :page_models])))
        (is (= ["0.3.0" "0.3.0" "0.1.0"] (mapv #(get-in % ["snapshot" "case" "schema_version"]) sheets)))
        (is (= {"x" 321 "y" 456} (get-in sheets [0 "snapshot" "positions" "unit:column-01"])))
        (is (nil? (get-in sheets [1 "snapshot" "positions" "unit:column-01"])))
        (is (= raw (get-in sheets [2 "snapshot"])))
        (is (= snap (:snapshot (store/get-version db "drawing" "shared-formal" 1))))
        (let [base (:snapshot saved)
              moved (-> base (assoc-in ["positions" "unit:column-01"] {"x" 400 "y" 500})
                        (assoc-in ["drawing_book" "sheets" 0 "snapshot" "positions" "unit:column-01"] {"x" 400 "y" 500}))
              next (store/experimental-save-branch-geometry! db "shared-formal" 2 moved "共享图面调整")]
          (is (= 3 (:version next)))
          (is (= bindings (get-in next [:shared_model :page_models])))
          (is (= {"x" 400 "y" 500} (get-in next [:snapshot "positions" "unit:column-01"])))
          (is (nil? (get-in next [:snapshot "drawing_book" "sheets" 1 "snapshot" "positions" "unit:column-01"]))))
        (is (= :conflict (code-of #(store/experimental-commit-branch-draft! db "shared-formal" draft-id 1)))))))))

(deftest branch-unit-position-needs-client-capability-for-opening
  (with-db (fn [db]
    (let [events [{"kind" "move-unit" "unit_id" "column-01" "x" 321 "y" 456}]
          _ (store/create-asset! db "drawing" "unit-cap" "合成" (snapshot) "初始")
          _ (store/create-branch-preview-record! db "unit-cap" 1 "legacy" draft-id "草稿" events)
          app (web/handler db nil) uri (str "/api/drawings/unit-cap/branch-drafts/" draft-id)
          old (json/read-str (:body (app {:request-method :get :uri uri})))
          newer (json/read-str (:body (app {:request-method :get :uri uri :query-string "branch_unit_positions=1"})))]
      (is (false? (get old "replay_verified")))
      (is (re-find #"未声明支持" (get old "note")))
      (is (true? (get newer "replay_verified")))
      (is (= {"x" 321 "y" 456} (get-in newer ["unit_positions" "column-01"])))))))

(deftest replay-version-113-keeps-device-position
  (with-db (fn [db]
    (let [events [{"kind" "move-unit" "unit_id" "column-01" "x" 321 "y" 456}]]
      (store/create-asset! db "drawing" "old113" "合成" (snapshot) "初始")
      (with-redefs [draft/replay-version "1.13.0"]
        (store/create-branch-preview-record! db "old113" 1 "legacy" draft-id "旧草稿" events))
      (let [record (store/get-branch-preview-record db "old113" draft-id)]
        (is (= "1.13.0" (:replay_version record)))
        (is (= "1.24.0" (:current_replay_version record)))
        (is (:replay_verified record))
        (is (= {"x" 321 "y" 456} (get-in record [:unit_positions "column-01"]))))))))

(deftest replay-version-112-record-keeps-its-original-meaning
  (with-db (fn [db]
    (let [events [(apply-event (add-junction))]]
      (store/create-asset! db "drawing" "old112" "合成" (snapshot) "初始")
      (with-redefs [draft/replay-version "1.12.0"]
        (store/create-branch-preview-record! db "old112" 1 "legacy" draft-id "旧草稿" events))
      (let [record (store/get-branch-preview-record db "old112" draft-id)]
        (is (= "1.12.0" (:replay_version record)))
        (is (= "1.24.0" (:current_replay_version record)))
        (is (:replay_verified record))
        (is (= {} (:unit_positions record))))))))

(deftest replay-version-111-record-remains-readable-when-candidate-is-unchanged
  (with-db (fn [db]
    (let [events [(apply-event {"action" "change-stream-condition" "id" "feed"
                                "field" "temperature_k" "value" 320 "reason" "旧温度依据"})]
          snap (-> (snapshot) (assoc-in ["case" "provenance" "origin"] "manual")
                   (assoc-in ["case" "simulation" "run_status"] "unknown"))]
      (store/create-asset! db "drawing" "old111" "合成" snap "初始")
      (with-redefs [draft/replay-version "1.11.0"]
        (store/create-branch-preview-record! db "old111" 1 "legacy" draft-id "旧草稿" events))
      (let [record (store/get-branch-preview-record db "old111" draft-id)]
        (is (= "1.11.0" (:replay_version record)))
        (is (= "1.24.0" (:current_replay_version record)))
        (is (:replay_verified record))
        (is (= 320 (get-in record [:candidate "streams" 0 "temperature_k"]))))))))

(deftest replay-version-110-record-remains-readable-when-candidate-is-unchanged
  (with-db (fn [db]
    (let [events [(apply-event {"action" "change-stream-composition" "id" "feed"
                                "fractions" {"methanol" 0.4 "water" 0.6} "reason" "旧组成依据"})]
          snap (-> (snapshot) (assoc-in ["case" "provenance" "origin"] "manual")
                   (assoc-in ["case" "simulation" "run_status"] "unknown"))]
      (store/create-asset! db "drawing" "old110" "合成" snap "初始")
      (with-redefs [draft/replay-version "1.10.0"]
        (store/create-branch-preview-record! db "old110" 1 "legacy" draft-id "旧草稿" events))
      (let [record (store/get-branch-preview-record db "old110" draft-id)]
        (is (= "1.10.0" (:replay_version record)))
        (is (= "1.24.0" (:current_replay_version record)))
        (is (:replay_verified record))
        (is (= {"methanol" 0.4 "water" 0.6} (get-in record [:candidate "streams" 0 "mass_fractions"])))
        (is (= "旧组成依据" (get-in record [:candidate "streams" 0 "field_provenance" "mass_fractions" "source_reference"]))))))))

(deftest replay-version-19-record-remains-readable-when-candidate-is-unchanged
  (with-db (fn [db]
    (let [events [(apply-event (add-junction))]]
      (store/create-asset! db "drawing" "old19" "合成" (snapshot) "初始")
      (with-redefs [draft/replay-version "1.9.0"]
        (store/create-branch-preview-record! db "old19" 1 "legacy" draft-id "旧草稿" events))
      (let [record (store/get-branch-preview-record db "old19" draft-id)]
        (is (= "1.9.0" (:replay_version record)))
        (is (= "1.24.0" (:current_replay_version record)))
        (is (:replay_verified record)))))))

(deftest replay-version-18-record-remains-readable-when-candidate-is-unchanged
  (with-db (fn [db]
    (let [events [(apply-event (add-junction))]]
      (store/create-asset! db "drawing" "old18" "合成" (snapshot) "初始")
      (with-redefs [draft/replay-version "1.8.0"]
        (store/create-branch-preview-record! db "old18" 1 "legacy" draft-id "旧草稿" events))
      (let [record (store/get-branch-preview-record db "old18" draft-id)]
        (is (= "1.8.0" (:replay_version record)))
        (is (= "1.24.0" (:current_replay_version record)))
        (is (:replay_verified record)))))))

(deftest previous-draft-version-is-replayed-under-stronger-identity-rules
  (with-db
    (fn [db]
      (let [events [(apply-event (add-junction))]]
        (store/create-asset! db "drawing" "old-draft" "合成" (snapshot) "初始")
        (with-redefs [draft/replay-version "1.0.0"]
          (store/create-branch-preview-record! db "old-draft" 1 "legacy" draft-id "旧草稿" events))
        (let [record (store/get-branch-preview-record db "old-draft" draft-id)]
          (is (= "1.0.0" (:replay_version record)))
          (is (= "1.24.0" (:current_replay_version record)))
          (is (:replay_verified record))
          (is (some #{"feed"} (:reserved_streams record))))))))

(deftest incompatible-old-draft-stays-frozen-and-read-only
  (with-db
    (fn [db]
      (let [provenance {"origin" "manual" "source_reference" "合成依据"}
            stream {"id" "old-branch" "name" "合成物流" "from" {"junction_id" "j1" "port_id" "out"} "to" nil
                    "temperature_k" nil "pressure_pa_abs" nil "mass_flow_kg_h" nil "mass_fractions" nil
                    "field_provenance" {"name" provenance "from" provenance "to" provenance}}
            add (apply-event {"action" "add-stream" "stream" stream})
            events [(apply-event (add-junction)) add {"kind" "undo"} add]
            original edit/preview-with-reservations]
        (store/create-asset! db "drawing" "legacy-conflict" "合成" (snapshot) "初始")
        (let [old (with-redefs [draft/replay-version "1.0.0"
                                edit/preview-with-reservations (fn [candidate operations reservations]
                                                                 (original candidate operations (dissoc reservations :streams)))]
                    (store/create-branch-preview-record! db "legacy-conflict" 1 "legacy" draft-id "旧草稿" events))
              read-back (store/get-branch-preview-record db "legacy-conflict" draft-id)]
          (is (false? (:replay_verified read-back)))
          (is (= (:candidate old) (:candidate read-back)))
          (is (nil? (:reserved_streams read-back)))
          (is (re-find #"仅可查看" (:note read-back))))))))

(deftest impact-report-follows-explicit-shared-models-and-preserves-the-book
  (with-db
    (fn [db]
      (let [raw (snapshot)
            pid-data (-> (pid/proposals {:version 1 :snapshot raw})
                         (assoc-in ["items" 0 "status"] "confirmed")
                         (assoc-in ["items" 0 "reviewer"] "合成审核者"))
            second-page (assoc raw "pid" pid-data "routes" {"stream:feed" [{"x" 1 "y" 2}]}
                                   "label_offsets" {"stream:feed" {"distance" 0.5 "offset" 10}})
            sheet (fn [id kind content] {"id" id "kind" kind "title" id "drawing_number" "" "revision" "" "scale" "" "date" ""
                                          "drawn_by" "" "checked_by" "" "approved_by" "" "description" "" "snapshot" content})
            book {"schema_version" "1.0.0" "active_id" "s1"
                  "project" {"company" "" "project_name" "" "project_number" "" "client" "" "discipline" ""}
                  "sheets" [(sheet "s1" "pfd" raw) (sheet "s2" "pid" second-page) (sheet "s3" "pfd" raw)]}
            snap (assoc raw "drawing_book" book)
            old-target (get-in raw ["case" "streams" 0 "to"])
            provenance {"origin" "manual" "source_reference" "合成依据"}
            branch {"id" "branch-a" "name" "合成物流" "from" {"junction_id" "j1" "port_id" "out"} "to" old-target
                    "temperature_k" nil "pressure_pa_abs" nil "mass_flow_kg_h" nil "mass_fractions" nil
                    "field_provenance" {"name" provenance "from" provenance "to" provenance}}
            events [(apply-event (add-junction) {"action" "reconnect" "stream_id" "feed" "side" "to"
                                                 "endpoint" {"junction_id" "j1" "port_id" "in"} "reason" "合成重连"}
                                 {"action" "add-stream" "stream" branch})
                    {"kind" "move-junction" "junction_id" "j1" "x" 120 "y" 180}
                    {"kind" "set-route" "stream_id" "feed" "vertices" [{"x" 20 "y" 30}]}
                    {"kind" "set-label" "stream_id" "feed" "distance" 0.3 "offset" -20}]
            app (web/handler db)]
        (store/create-asset! db "drawing" "impact-book" "合成" snap "初始" nil {"s1" "a" "s2" "a" "s3" "b"})
        (store/create-branch-preview-record! db "impact-book" 1 "s1" draft-id "草稿" events)
        (let [response (app {:request-method :get :uri (str "/api/drawings/impact-book/branch-drafts/" draft-id "/impact")})
              report (json/read-str (:body response)) pages (get report "affected_pages") second-report (second pages)]
          (is (= 200 (:status response)))
          (is (= "explicit-shared-model" (get report "scope")))
          (is (= ["s1" "s2"] (mapv #(get % "sheet_id") pages)))
          (is (= ["j1"] (mapv #(get % "id") (get report "junction_differences"))))
          (is (= "added" (get-in report ["junction_differences" 0 "change"])))
          (is (= "j1" (get-in report ["junction_differences" 0 "after" "id"])))
          (is (= "s1" (get-in report ["drawing_overrides" "page_id"])))
          (is (= [{"id" "j1" "position" {"x" 120 "y" 180}}] (get-in report ["drawing_overrides" "junction_positions"])))
          (is (= [{"stream_id" "feed" "vertices" [{"x" 20 "y" 30}]}] (get-in report ["drawing_overrides" "routes"])))
          (is (= [{"stream_id" "feed" "position" {"distance" 0.3 "offset" -20}}] (get-in report ["drawing_overrides" "labels"])))
          (is (nil? (get-in report ["junction_differences" 0 "before"])))
          (is (= ["branch-a"] (get report "added_streams")))
          (is (= ["feed"] (get report "reconnected_streams")))
          (is (= ["feed"] (get second-report "manual_routes") (get second-report "manual_labels")))
          (is (= 1 (get second-report "decisions_needing_review")))
          (is (= 2 (count (get second-report "pid_references"))))
          (is (= snap (:snapshot (store/get-version db "drawing" "impact-book" 1))))
          (is (= 1 (:head_version (store/get-version db "drawing" "impact-book" 1))))
          (is (false? (get report "stale")))
          (let [application (app {:request-method :get :uri (str "/api/drawings/impact-book/branch-drafts/" draft-id "/application-preview")})
                plan (json/read-str (:body application))]
            (is (= 200 (:status application)))
            (is (= "no-store" (get-in application [:headers "Cache-Control"])))
            (is (true? (get plan "available")))
            (is (true? (get plan "active_page_consistent")))
            (is (true? (get plan "candidate_drawing_fields_checked")))
            (let [record (store/get-branch-preview-record db "impact-book" draft-id)
                  trace (get plan "draft_trace")]
              (is (= "s1" (get trace "page_id")))
              (is (= (:events_sha256 record) (get trace "events_sha256")))
              (is (= (:candidate_sha256 record) (get trace "candidate_sha256")))
              (is (= (:replay_version record) (get trace "saved_replay_version")))
              (is (= (:current_replay_version record) (get trace "current_replay_version")))
              (is (= 4 (get trace "event_count")))
              (is (= (count (:changes record)) (get trace "active_change_count"))))
            (is (= "clear" (get-in plan ["history_precheck" "status"])))
            (is (true? (get-in plan ["history_precheck" "complete"])))
            (is (= [1 1 2] (mapv #(get-in plan ["history_precheck" %])
                                     ["checked_stream_count" "checked_junction_count" "checked_port_count"])))
            (is (= ["s1" "s2"] (mapv #(get % "sheet_id") (get plan "affected_pages"))))
            (is (= 1 (get-in plan ["affected_pages" 1 "decisions_needing_review"])))
            (is (every? #(true? (get % "layout_objects_checked")) (get plan "affected_pages")))
            (is (= ["stream:feed"] (get-in plan ["affected_pages" 1 "cleared_routes"])))
            (is (not (contains? plan "snapshot")))
            (let [url (str "/api/drawings/impact-book/branch-drafts/" draft-id "/application-preview/pages/")
                  page-response (app {:request-method :get :uri (str url "s1")})
                  preview (json/read-str (:body page-response))]
              (is (= 200 (:status page-response)))
              (is (= "no-store" (get-in page-response [:headers "Cache-Control"])))
              (is (= "0.3.0" (get-in preview ["snapshot" "case" "schema_version"])))
              (is (= {"x" 120 "y" 180} (get-in preview ["snapshot" "positions" "junction:j1"])))
              (is (= [{"x" 20 "y" 30}] (get-in preview ["snapshot" "routes" "stream:feed"])))
              (let [pid-response (app {:request-method :get :uri (str url "s2")})
                    pid-page (json/read-str (:body pid-response))]
                (is (= 200 (:status pid-response)))
                (is (= "pid" (get pid-page "kind")))
                (is (= "needs-review" (get-in pid-page ["snapshot" "pid" "items" 0 "status"])))
                (is (nil? (get-in pid-page ["snapshot" "pid" "items" 0 "reviewer"]))))
              (is (= 404 (:status (app {:request-method :get :uri (str url "s3")})))))
            (is (= snap (:snapshot (store/get-version db "drawing" "impact-book" 1)))))
          (let [other-id "a0000000-0000-4000-8000-000000000002"
                _ (store/create-branch-preview-record! db "impact-book" 1 "s1" other-id "撤销测试" (conj events {"kind" "undo"}))
                undone (store/get-branch-preview-impact db "impact-book" other-id)]
            (is (empty? (get-in undone [:drawing_overrides :labels])))
            (is (= ["feed"] (mapv :stream_id (get-in undone [:drawing_overrides :routes]))))))))))

(deftest impact-without-explicit-sharing-never-infers-a-shared-model
  (let [raw (snapshot) sheet (fn [id] {"id" id "title" id "snapshot" raw})
        book (assoc raw "drawing_book" {"sheets" [(sheet "one") (sheet "two")]})
        result (impact/report book nil "one" (assoc (get raw "case") "junctions" []) [])]
    (is (= "selected-page-only" (:scope result)))
    (is (= ["one"] (mapv :sheet_id (:affected_pages result))))
    (is (false? (:model_has_operations result)))
    (is (thrown? clojure.lang.ExceptionInfo (impact/report book {"two" "a"} "one" (get raw "case") [])))))

(deftest junction-impact-shows-final-differences-not-intermediate-operations
  (let [snap (snapshot)
        a {"id" "a" "name" "A" "source" {"origin" "unknown" "source_reference" nil}
           "ports" [{"id" "in" "direction" "in"} {"id" "out" "direction" "out"}]}
        b (assoc a "id" "b") c (assoc a "id" "c")
        base (assoc-in snap ["case" "junctions"] [a b])
        candidate (assoc (get base "case") "junctions" [(assoc a "name" "A changed") c])
        changes [{:action "rename-junction"} {:action "remove-junction"} {:action "add-junction"}]
        report (impact/report base nil "legacy" candidate changes)
        same (impact/report base nil "legacy" (get base "case") [{:action "add-junction"} {:action "remove-junction"}])]
    (is (= ["a" "b" "c"] (mapv :id (:junction_differences report))))
    (is (= ["modified" "removed" "added"] (mapv :change (:junction_differences report))))
    (is (= a (:before (first (:junction_differences report)))))
    (is (= "A changed" (get-in report [:junction_differences 0 :after "name"])))
    (is (empty? (:junction_differences same)))
    (is (:model_has_operations same))
    (is (= [a b] (get-in base ["case" "junctions"])))))

(deftest branch-book-application-preview-preserves-page-scope-and-review
  (let [raw (-> (snapshot) (assoc-in ["positions" "boundary:in:feed"] {"x" 1 "y" 2})
                (assoc-in ["routes" "stream:feed"] [{"x" 3 "y" 4}])
                (assoc-in ["label_offsets" "stream:feed"] {"distance" 0.5 "offset" 5}))
        pid-data (-> (pid/proposals {:version 1 :snapshot raw})
                     (assoc-in ["items" 0 "status"] "confirmed")
                     (assoc-in ["items" 0 "reviewer"] "合成人员"))
        second-page (-> raw (assoc "pid" pid-data)
                        (assoc-in ["case" "drawing_rules"] {"require_equipment_tags" true}))
        sheet (fn [id kind content] {"id" id "kind" kind "title" id "drawing_number" "" "revision" "" "scale" "" "date" ""
                                     "drawn_by" "" "checked_by" "" "approved_by" "" "description" "" "snapshot" content})
        book {"schema_version" "1.0.0" "active_id" "s1"
              "project" {"company" "" "project_name" "" "project_number" "" "client" "" "discipline" ""}
              "sheets" [(sheet "s1" "pfd" raw) (sheet "s2" "pid" second-page) (sheet "s3" "pfd" raw)]}
        snap (assoc raw "drawing_book" book)
        provenance {"origin" "manual" "source_reference" "合成依据"}
        incoming {"id" "branch-upstream" "name" "合成支路" "from" nil "to" {"junction_id" "j1" "port_id" "in"}
                  "temperature_k" nil "pressure_pa_abs" nil "mass_flow_kg_h" nil "mass_fractions" nil
                  "field_provenance" {"name" provenance "from" provenance "to" provenance}}
        events [(apply-event (add-junction) {"action" "reconnect" "stream_id" "feed" "side" "from"
                                             "endpoint" {"junction_id" "j1" "port_id" "out"} "reason" "合成重连"}
                             {"action" "add-stream" "stream" incoming})
                {"kind" "move-junction" "junction_id" "j1" "x" 120 "y" 180}
                {"kind" "move-unit" "unit_id" "column-01" "x" 321 "y" 456}
                {"kind" "set-route" "stream_id" "feed" "vertices" [{"x" 20 "y" 30}]}
                {"kind" "set-label" "stream_id" "feed" "distance" 0.3 "offset" -20}]
        replay (draft/replay (get second-page "case") events)
        result (apply-preview/preview snap {"s1" "a" "s2" "a" "s3" "b"} "s2" (:candidate replay) replay)
        target (:snapshot result) s1 (get-in target ["drawing_book" "sheets" 0 "snapshot"])
        s2 (get-in target ["drawing_book" "sheets" 1 "snapshot"])
        s3 (get-in target ["drawing_book" "sheets" 2 "snapshot"])]
    (is (:available result))
    (is (= ["s1" "s2"] (mapv :sheet_id (:affected_pages result))))
    (is (false? (get-in result [:affected_pages 0 :is_draft_page])))
    (is (= {:junction_positions 1 :unit_positions 1 :routes 1 :labels 1} (get-in result [:affected_pages 1 :override_counts])))
    (is (= {"x" 321 "y" 456} (get-in s2 ["positions" "unit:column-01"])))
    (is (nil? (get-in s1 ["positions" "unit:column-01"])))
    (is (nil? (get-in s3 ["positions" "unit:column-01"])))
    (is (= ["stream:feed"] (get-in result [:affected_pages 0 :cleared_routes])))
    (is (= ["boundary:in:feed"] (get-in result [:affected_pages 1 :cleared_boundaries])))
    (is (= 1 (get-in result [:affected_pages 1 :decisions_needing_review])))
    (is (= "needs-review" (get-in s2 ["pid" "items" 0 "status"])))
    (is (nil? (get-in s2 ["pid" "items" 0 "reviewer"])))
    (is (nil? (get-in s1 ["routes" "stream:feed"])))
    (is (= [{"x" 20 "y" 30}] (get-in s2 ["routes" "stream:feed"])))
    (is (= {"distance" 0.3 "offset" -20} (get-in s2 ["label_offsets" "stream:feed"])))
    (is (= {"x" 120 "y" 180} (get-in s2 ["positions" "junction:j1"])))
    (is (nil? (get-in s1 ["positions" "junction:j1"])))
    (is (nil? (get-in s1 ["positions" "boundary:in:feed"])))
    (is (= {"require_equipment_tags" true} (get-in s2 ["case" "drawing_rules"])))
    (is (nil? (get-in s1 ["case" "drawing_rules"])))
    (is (= raw s3))
    (is (= (get target "case") (get s1 "case")))
    (let [independent-active (assoc-in snap ["drawing_book" "active_id"] "s3")
          preview (apply-preview/preview independent-active {"s1" "a" "s2" "a" "s3" "b"} "s2" (:candidate replay) replay)]
      (is (= raw (dissoc (:snapshot preview) "drawing_book")))
      (is (= raw (get-in preview [:snapshot "drawing_book" "sheets" 2 "snapshot"]))))
    (is (= snap (assoc raw "drawing_book" book)))
    (let [undone (draft/replay (get second-page "case") (conj events {"kind" "undo"}))
          rechecked (apply-preview/preview snap {"s1" "a" "s2" "a" "s3" "b"} "s2" (:candidate undone) undone)]
      (is (nil? (get-in rechecked [:snapshot "drawing_book" "sheets" 1 "snapshot" "label_offsets" "stream:feed"])))
      (is (= [{"x" 20 "y" 30}] (get-in rechecked [:snapshot "drawing_book" "sheets" 1 "snapshot" "routes" "stream:feed"]))))
    (is (thrown? clojure.lang.ExceptionInfo (apply-preview/preview snap {"s2" "a"} "s2" (:candidate replay) replay)))))

(deftest branch-book-application-preview-conservatively-invalidates-on-schema-change
  (let [raw (snapshot)
        pid-data (-> (pid/proposals {:version 1 :snapshot raw})
                     (assoc-in ["items" 0 "status"] "confirmed")
                     (assoc-in ["items" 0 "reviewer"] "合成人员"))
        snap (assoc raw "pid" pid-data)
        replay (draft/replay (get snap "case") [])
        result (apply-preview/preview snap nil "legacy" (:candidate replay) replay)]
    (is (:available result))
    (is (= "needs-review" (get-in result [:snapshot "pid" "items" 0 "status"])))
    (is (= 1 (get-in result [:affected_pages 0 :decisions_needing_review])))
    (is (empty? (get-in result [:affected_pages 0 :cleared_routes])))
    (is (= "confirmed" (get-in snap ["pid" "items" 0 "status"])))))

(deftest branch-book-application-preview-blocks-removed-pid-references
  (let [raw (-> (snapshot) (assoc-in ["case" "provenance" "origin"] "manual")
                (assoc-in ["case" "simulation" "run_status"] "unknown"))
        pid-data (pid/proposals {:version 1 :snapshot raw})
        snap (assoc raw "pid" pid-data)
        replay (draft/replay (get snap "case") [(apply-event {"action" "remove-stream" "id" "feed" "reason" "合成删除"})])
        result (apply-preview/preview snap nil "legacy" (:candidate replay) replay)]
    (is (false? (:available result)))
    (is (nil? (:snapshot result)))
    (is (= #{"v-feed" "i-feed"} (set (map :candidate_id (:blockers result)))))
    (is (every? #(= "feed" (:stream_id %)) (:blockers result)))
    (is (= pid-data (get snap "pid")))
    (let [sample (first (get pid-data "items"))
          many (assoc-in snap ["pid" "items"] (mapv #(assoc sample "id" (str "candidate-" %)) (range 25)))
          all (apply-preview/preview many nil "legacy" (:candidate replay) replay)]
      (is (false? (:available all)))
      (is (= 25 (count (:blockers all))))
      (is (= (set (map #(str "candidate-" %) (range 25))) (set (map :candidate_id (:blockers all))))))))

(deftest branch-book-application-preview-keeps-independent-model-candidates
  (let [raw (-> (snapshot) (assoc-in ["case" "provenance" "origin"] "manual")
                (assoc-in ["case" "simulation" "run_status"] "unknown"))
        other (assoc raw "pid" (pid/proposals {:version 1 :snapshot raw}))
        sheet (fn [id kind content] {"id" id "kind" kind "title" id "drawing_number" "" "revision" "" "scale" "" "date" ""
                                     "drawn_by" "" "checked_by" "" "approved_by" "" "description" "" "snapshot" content})
        book {"schema_version" "1.0.0" "active_id" "s1"
              "project" {"company" "" "project_name" "" "project_number" "" "client" "" "discipline" ""}
              "sheets" [(sheet "s1" "pfd" raw) (sheet "s2" "pid" other)]}
        snap (assoc raw "drawing_book" book)
        replay (draft/replay (get raw "case") [(apply-event {"action" "remove-stream" "id" "feed" "reason" "合成删除"})])
        result (apply-preview/preview snap {"s1" "a" "s2" "b"} "s1" (:candidate replay) replay)]
    (is (:available result))
    (is (= ["s1"] (mapv :sheet_id (:affected_pages result))))
    (is (= other (get-in result [:snapshot "drawing_book" "sheets" 1 "snapshot"])))
    (is (= other (get-in snap ["drawing_book" "sheets" 1 "snapshot"])))))

(deftest flow-changes-list-candidate-impact-without-claiming-routes-will-be-removed
  (let [snap (-> (snapshot)
                 (assoc-in ["routes" "stream:feed"] [{"x" 20 "y" 30}])
                 (assoc-in ["label_offsets" "stream:feed"] {"distance" 0.5 "offset" 0})
                 (assoc "pid" {"items" [{"id" "i1" "stream_id" "feed" "status" "confirmed"}]}))
        candidate (-> (get snap "case") (assoc-in ["streams" 0 "mass_flow_kg_h"] nil)
                      (assoc-in ["streams" 0 "field_provenance" "mass_flow_kg_h"] {"origin" "manual" "source_reference" "测试"}))
        result (impact/report snap nil "legacy" candidate [{:action "change-stream-flow"}])
        page (first (:affected_pages result))]
    (is (= ["feed"] (:flow_changed_streams result)))
    (is (empty? (:reconnected_streams result)))
    (is (empty? (:manual_routes page)))
    (is (empty? (:manual_labels page)))
    (is (= ["i1"] (mapv :id (:pid_references page))))
    (is (= 1 (:decisions_needing_review page)))
    (let [only-composition (assoc-in (get snap "case") ["streams" 0 "mass_fractions"] nil)
          report (impact/report snap nil "legacy" only-composition [{:action "change-stream-composition"}])
          page (first (:affected_pages report))]
      (is (= ["feed"] (:composition_changed_streams report)))
      (is (empty? (:manual_routes page)))
      (is (= ["i1"] (mapv :id (:pid_references page)))))
    (let [only-temperature (assoc-in (get snap "case") ["streams" 0 "temperature_k"] 320)
          report (impact/report snap nil "legacy" only-temperature [{:action "change-stream-condition"}])
          page (first (:affected_pages report))]
      (is (= ["feed"] (:condition_changed_streams report)))
      (is (empty? (:manual_routes page)))
      (is (= ["i1"] (mapv :id (:pid_references page)))))))

(deftest stream-history-check-finds-retired-ids-without-writing
  (with-db
    (fn [db]
      (let [present (snapshot) past (assoc-in present ["case" "streams" 0 "id"] "old-stream")
            provenance {"origin" "manual" "source_reference" "合成依据"}
            stream {"id" "OLD-STREAM" "name" "合成物流" "from" {"junction_id" "j1" "port_id" "out"} "to" nil
                    "temperature_k" nil "pressure_pa_abs" nil "mass_flow_kg_h" nil "mass_fractions" nil
                    "field_provenance" {"name" provenance "from" provenance "to" provenance}}
            events [(apply-event (add-junction) {"action" "add-stream" "stream" stream})]
            app (web/handler db)]
        (store/create-asset! db "drawing" "stream-history" "合成" past "初始")
        (store/save-version! db "drawing" "stream-history" 1 present "替换物流")
        (store/create-branch-preview-record! db "stream-history" 2 "legacy" draft-id "草稿" events)
        (let [response (app {:request-method :get :uri (str "/api/drawings/stream-history/branch-drafts/" draft-id "/stream-history")})
              result (json/read-str (:body response))]
          (is (= 200 (:status response)))
          (is (= ["OLD-STREAM"] (get result "checked_stream_ids")))
          (is (= [1] (get-in result ["matches" 0 "versions"])))
          (is (= 1 (get-in result ["matches" 0 "version_count"])))
          (let [precheck (:history_precheck (store/get-branch-application-preview db "stream-history" draft-id))]
            (is (= "conflict" (:status precheck)))
            (is (= 1 (:stream_conflict_count precheck)))
            (is (= [1 1 2] (mapv precheck [:checked_stream_count :checked_junction_count :checked_port_count])))
            (is (:complete precheck)))
          (is (true? (get result "junction_history_checked")))
          (is (false? (get result "stale")))
          (is (= present (:snapshot (store/get-version db "drawing" "stream-history" 2))))
          (is (= 2 (:head_version (store/get-version db "drawing" "stream-history" 2)))))))))

(deftest shared-stream-history-checks-pre-migration-case-history
  (with-db
    (fn [db]
      (let [present (snapshot) past (assoc-in present ["case" "streams" 0 "id"] "old-stream")
            sheet (fn [content] {"id" "s1" "kind" "pfd" "title" "合成" "drawing_number" "" "revision" "" "scale" "" "date" ""
                                 "drawn_by" "" "checked_by" "" "approved_by" "" "description" "" "snapshot" content})
            book (fn [content] (assoc content "drawing_book" {"schema_version" "1.0.0" "active_id" "s1"
                       "project" {"company" "" "project_name" "" "project_number" "" "client" "" "discipline" ""}
                       "sheets" [(sheet content)]}))
            provenance {"origin" "manual" "source_reference" "合成依据"}
            stream {"id" "OLD-STREAM" "name" "合成物流" "from" {"junction_id" "j1" "port_id" "out"} "to" nil
                    "temperature_k" nil "pressure_pa_abs" nil "mass_flow_kg_h" nil "mass_fractions" nil
                    "field_provenance" {"name" provenance "from" provenance "to" provenance}}
            events [(apply-event (add-junction) {"action" "add-stream" "stream" stream})]]
        (store/create-asset! db "drawing" "shared-history" "合成" (book past) "初始")
        (store/save-version! db "drawing" "shared-history" 1 (book present) "替换物流")
        (let [plan (store/create-model-migration-plan! db "shared-history" 2 {"s1" "m"})]
          (store/commit-model-migration! db "shared-history" 2 (:id plan)))
        (store/create-branch-preview-record! db "shared-history" 3 "s1" draft-id "草稿" events)
        (let [result (store/branch-preview-stream-history db "shared-history" draft-id)]
          (is (= ["OLD-STREAM"] (:checked_stream_ids result)))
          (is (= [1] (get-in result [:matches 0 :versions])))
          (is (re-find #"同模型" (:scope result)))
          (is (= 3 (:head_version (store/get-version db "drawing" "shared-history" 3)))))))))

(deftest position-events-replay-undo-and-follow-junction-lifecycle
  (let [source (base) add (apply-event (add-junction))
        move {"kind" "move-junction" "junction_id" "j1" "x" 123.5 "y" 456}
        removal (apply-event {"action" "remove-junction" "id" "j1" "reason" "合成删除依据"})
        moved (draft/replay source [add move]) removed (draft/replay source [add move removal])
        undo-delete (draft/replay source [add move removal {"kind" "undo"}])
        undo-move (draft/replay source [add move {"kind" "undo"}])]
    (is (= {"x" 123.5 "y" 456} (get-in moved [:junction_positions "j1"])))
    (is (= {} (:junction_positions removed)))
    (is (= (:junction_positions moved) (:junction_positions undo-delete)))
    (is (= {} (:junction_positions undo-move)))
    (is (= (:candidate moved) (:candidate undo-move)))
    (is (= (:changes moved) (:changes undo-move)))
    (doseq [bad [(assoc move "x" 1000001) (assoc move "y" nil) (assoc move "junction_id" "missing") (assoc move "extra" true)]]
      (is (thrown? clojure.lang.ExceptionInfo (draft/replay source [add bad]))))
    (is (thrown? clojure.lang.ExceptionInfo (draft/replay source [add move move])))))

(deftest saved-draft-replays-frozen-positions
  (with-db
    (fn [db]
      (let [events [(apply-event (add-junction)) {"kind" "move-junction" "junction_id" "j1" "x" 125 "y" 445}]]
        (store/create-asset! db "drawing" "position-draft" "合成" (snapshot) "初始")
        (store/create-branch-preview-record! db "position-draft" 1 "legacy" draft-id "草稿" events)
        (let [record (store/get-branch-preview-record db "position-draft" draft-id)]
          (is (:replay_verified record))
          (is (= {"x" 125 "y" 445} (get-in record [:junction_positions "j1"])))
          (is (= 1 (:head_version (store/get-version db "drawing" "position-draft" 1)))))))))

(deftest explicit-routes-are-replayed-undone-and-cleared-on-reconnection
  (let [source (base) add (apply-event (add-junction))
        route {"kind" "set-route" "stream_id" "feed" "vertices" [{"x" 100 "y" 200} {"x" 120 "y" 300}]}
        provenance {"origin" "manual" "source_reference" "合成依据"}
        stream {"id" "new-route" "name" "合成物流" "from" {"junction_id" "j1" "port_id" "out"}
                "to" (get-in source ["streams" 0 "to"]) "temperature_k" nil "pressure_pa_abs" nil
                "mass_flow_kg_h" nil "mass_fractions" nil "field_provenance" {"name" provenance "from" provenance "to" provenance}}
        change (apply-event {"action" "reconnect" "stream_id" "feed" "side" "to"
                             "endpoint" {"junction_id" "j1" "port_id" "in"} "reason" "合成重连"}
                            {"action" "add-stream" "stream" stream})
        moved (draft/replay source [add route]) reset (draft/replay source [add route change])
        restored (draft/replay source [add route change {"kind" "undo"}])]
    (is (= (get route "vertices") (get-in moved [:route_overrides "feed"])))
    (is (= {} (:route_overrides reset)))
    (is (= (:route_overrides moved) (:route_overrides restored)))
    (is (= {} (:route_overrides (draft/replay source [add route {"kind" "undo"}]))))
    (is (= [] (get-in (draft/replay source [add route (assoc route "vertices" [])]) [:route_overrides "feed"])))
    (doseq [bad [(assoc route "stream_id" "missing") (assoc route "vertices" [{"x" 1 "y" 1000001}])
                 (assoc route "vertices" [{"x" 1}]) (assoc route "extra" true)]]
      (is (thrown? clojure.lang.ExceptionInfo (draft/replay source [add bad]))))
    (is (thrown? clojure.lang.ExceptionInfo (draft/replay source [add route route])))))

(deftest manual-labels-replay-undo-and-reset-on-reconnection
  (let [source (base) add (apply-event (add-junction))
        label {"kind" "set-label" "stream_id" "feed" "distance" 0.4 "offset" 35}
        provenance {"origin" "manual" "source_reference" "合成依据"}
        stream {"id" "new-label" "name" "合成物流" "from" {"junction_id" "j1" "port_id" "out"}
                "to" (get-in source ["streams" 0 "to"]) "temperature_k" nil "pressure_pa_abs" nil
                "mass_flow_kg_h" nil "mass_fractions" nil "field_provenance" {"name" provenance "from" provenance "to" provenance}}
        reconnect (apply-event {"action" "reconnect" "stream_id" "feed" "side" "to"
                                "endpoint" {"junction_id" "j1" "port_id" "in"} "reason" "合成"}
                               {"action" "add-stream" "stream" stream})
        changed (draft/replay source [add label]) reset (draft/replay source [add label reconnect])]
    (is (= {"distance" 0.4 "offset" 35} (get-in changed [:label_overrides "feed"])))
    (is (= {} (:label_overrides reset)))
    (is (= (:label_overrides changed) (:label_overrides (draft/replay source [add label reconnect {"kind" "undo"}]))))
    (is (= {} (:label_overrides (draft/replay source [add label {"kind" "undo"}]))))
    (doseq [bad [(assoc label "distance" 1.1) (assoc label "offset" -1001) (assoc label "stream_id" "missing")
                 (assoc label "distance" nil) (assoc label "extra" true)]]
      (is (thrown? clojure.lang.ExceptionInfo (draft/replay source [add bad]))))
    (is (thrown? clojure.lang.ExceptionInfo (draft/replay source [add label label])))))

(deftest mixed-layout-events-undo-without-changing-process-or-identity
  (let [source (base) add (apply-event (add-junction))
        move {"kind" "move-junction" "junction_id" "j1" "x" 120 "y" 180}
        route {"kind" "set-route" "stream_id" "feed" "vertices" [{"x" 20 "y" 30}]}
        label {"kind" "set-label" "stream_id" "feed" "distance" 0.3 "offset" -20}
        initial (draft/replay source [add]) all (draft/replay source [add move route label])
        one (draft/replay source [add move route label {"kind" "undo"}])
        two (draft/replay source [add move route label {"kind" "undo"} {"kind" "undo"}])
        three (draft/replay source [add move route label {"kind" "undo"} {"kind" "undo"} {"kind" "undo"}])]
    (is (= (:candidate initial) (:candidate all) (:candidate one) (:candidate two) (:candidate three)))
    (is (= (:reserved_junctions initial) (:reserved_junctions all) (:reserved_junctions three)))
    (is (= {} (:label_overrides one)))
    (is (= {"feed" [{"x" 20 "y" 30}]} (:route_overrides one)))
    (is (= {} (:route_overrides two)))
    (is (= {"j1" {"x" 120 "y" 180}} (:junction_positions two)))
    (is (= {} (:junction_positions three)))
    (is (= (:changes initial) (:changes all) (:changes three)))))

(deftest redo-restores-mixed-state-and-retired-identities-without-inference
  (let [source (base) add (apply-event (add-junction))
        move {"kind" "move-junction" "junction_id" "j1" "x" 120 "y" 180}
        route {"kind" "set-route" "stream_id" "feed" "vertices" [{"x" 20 "y" 30}]}
        label {"kind" "set-label" "stream_id" "feed" "distance" 0.3 "offset" -20}
        undo {"kind" "undo"} redo {"kind" "redo"}
        full (draft/replay source [add move route label])
        replayed (draft/replay source [add move route label undo undo undo redo redo redo])
        revived (draft/replay source [add undo redo])]
    (is (= (:candidate full) (:candidate replayed)))
    (is (= (:junction_positions full) (:junction_positions replayed)))
    (is (= (:route_overrides full) (:route_overrides replayed)))
    (is (= (:label_overrides full) (:label_overrides replayed)))
    (is (= (:changes full) (:changes replayed)))
    (is (= ["j1"] (:reserved_junctions revived)))
    (is (= "j1" (get-in revived [:candidate "junctions" 0 "id"])))
    (is (thrown? clojure.lang.ExceptionInfo (draft/replay source [redo])))
    (is (thrown? clojure.lang.ExceptionInfo (draft/replay source [add undo redo redo])))
    (is (thrown? clojure.lang.ExceptionInfo (draft/replay source [add move undo route redo])))
    (is (thrown? clojure.lang.ExceptionInfo (draft/replay source [add undo add])))))

(deftest junction-deletion-requires-and-records-explicit-reason
  (let [source (base) add (apply-event (add-junction))
        remove {"action" "remove-junction" "id" "j1" "reason" "合成删除依据"}
        result (draft/replay source [add (apply-event remove)])]
    (is (= "合成删除依据" (:reason (last (:changes result)))))
    (is (= "j1" (get-in (last (:changes result)) [:before "id"])))
    (is (thrown? clojure.lang.ExceptionInfo (draft/replay source [add (apply-event (dissoc remove "reason"))])))
    (is (thrown? clojure.lang.ExceptionInfo (draft/replay source [add (apply-event (assoc remove "reason" " "))])))
    (is (thrown? clojure.lang.ExceptionInfo (draft/replay source [add (apply-event (assoc remove "extra" true))])))))

(deftest legacy-junction-deletion-without-reason-is-frozen-not-silently-upgraded
  (with-db
    (fn [db]
      (let [events [(apply-event (add-junction)) (apply-event {"action" "remove-junction" "id" "j1"})]
            original edit/preview-with-reservations]
        (store/create-asset! db "drawing" "old-delete" "合成" (snapshot) "初始")
        (let [old (with-redefs [draft/replay-version "1.5.0"
                                edit/preview-with-reservations
                                (fn [candidate operations reservations]
                                  (original candidate (mapv #(if (= "remove-junction" (get % "action"))
                                                                (assoc % "reason" "模拟旧规则") %) operations) reservations))]
                    (store/create-branch-preview-record! db "old-delete" 1 "legacy" draft-id "旧草稿" events))
              frozen (store/get-branch-preview-record db "old-delete" draft-id)]
          (is (false? (:replay_verified frozen)))
          (is (= (:candidate old) (:candidate frozen)))
          (is (= events (:events frozen)))
          (is (re-find #"仅可查看" (:note frozen))))))))

(deftest junction-port-direction-change-needs-reason-and-an-unoccupied-port
  (let [source (base) add (apply-event (add-junction))
        change {"action" "change-junction-port-direction" "junction_id" "j1" "id" "out" "direction" "in" "reason" "合成方向依据"}
        after (draft/replay source [add (apply-event change)])
        undone (draft/replay source [add (apply-event change) {"kind" "undo"}])
        redone (draft/replay source [add (apply-event change) {"kind" "undo"} {"kind" "redo"}])
        provenance {"origin" "manual" "source_reference" "合成依据"}
        stream {"id" "connected" "name" "合成物流" "from" {"junction_id" "j1" "port_id" "out"} "to" nil
                "temperature_k" nil "pressure_pa_abs" nil "mass_flow_kg_h" nil "mass_fractions" nil
                "field_provenance" {"name" provenance "from" provenance "to" provenance}}
        connect (apply-event {"action" "add-stream" "stream" stream})]
    (is (= "in" (get-in after [:candidate "junctions" 0 "ports" 1 "direction"])))
    (is (= "out" (get-in undone [:candidate "junctions" 0 "ports" 1 "direction"])))
    (is (= (:candidate after) (:candidate redone)))
    (is (= ["out" "in" "合成方向依据"] ((juxt :before :after :reason) (last (:changes after)))))
    (doseq [bad [(assoc change "id" "missing") (assoc change "reason" "") (assoc change "direction" "out")
                 (assoc change "direction" "unknown") (assoc change "extra" true)]]
      (is (thrown? clojure.lang.ExceptionInfo (draft/replay source [add (apply-event bad)]))))
    (is (thrown? clojure.lang.ExceptionInfo (draft/replay source [add connect (apply-event change)])))
    (is (= "in" (get-in (draft/replay source [add connect (apply-event {"action" "remove-stream" "id" "connected" "reason" "合成删除"} change)])
                          [:candidate "junctions" 0 "ports" 1 "direction"])))))

(deftest branch-unit-history-detects-prior-identities-and-incomplete-versions
  (let [source (base) new-unit (assoc (added-unit) "id" "new-unit")
        candidate (update source "units" conj new-unit)
        old (update source "units" conj (assoc (added-unit) "id" "NEW-UNIT"))
        result (history/check source candidate [{:version 1 :models [old old]}
                                                {:version 2 :models [(assoc source "schema_version" "9.0.0")]}])]
    (is (false? (:unit_history_checked result)))
    (is (= ["new-unit"] (:checked_unit_ids result)))
    (is (= [{:unit_id "new-unit" :versions [1] :version_count 1}] (:unit_matches result)))
    (is (true? (:unit_history_checked (history/check source candidate [{:version 1 :models [old]}]))))
    (is (empty? (:unit_matches (history/check source candidate [{:version 1 :models [source]}]))))))

(deftest junction-history-respects-owner-and-incomplete-versions
  (let [source (base) candidate (:candidate (draft/replay source [(apply-event (add-junction))]))
        old (-> candidate (assoc-in ["junctions" 0 "id"] "J1")
                (assoc-in ["junctions" 0 "ports" 0 "id"] "IN")
                (assoc-in ["junctions" 0 "ports" 1 "id"] "other"))
        unrelated (assoc-in old ["junctions" 0 "id"] "other-junction")
        result (history/check source candidate [{:version 1 :models [old old unrelated]}
                                                {:version 2 :models [(assoc source "schema_version" "9.0.0")]}])]
    (is (false? (:junction_history_checked result)))
    (is (= [{:junction_id "j1" :versions [1] :version_count 1}] (:junction_matches result)))
    (is (= [{:junction_id "j1" :port_id "in" :versions [1] :version_count 1}] (:junction_port_matches result)))
    (is (= ["j1"] (:checked_junction_ids result)))
    (is (= 2 (count (:checked_junction_ports result))))
    (is (:junction_history_checked (history/check source candidate [{:version 1 :models [old]}])))))

(deftest junction-history-endpoint-scans-prior-versions-with-explicit-scope
  (with-db
    (fn [db]
      (let [snap (snapshot) events [(apply-event (add-junction))]
            historic (-> snap (assoc-in ["case" "schema_version"] "0.3.0")
                         (assoc-in ["case" "junctions"] [{"id" "J1" "name" "历史合成点"
                            "source" {"origin" "unknown" "source_reference" nil}
                            "ports" [{"id" "IN" "direction" "in"}]}]))]
        (store/create-asset! db "drawing" "history-junction" "合成" snap "初始")
        (store/save-version! db "drawing" "history-junction" 1 snap "第二版")
        ;; 仅在隔离测试数据库注入未来版本形状，验证扫描逻辑；当前正式契约仍拒绝 0.3。
        (jdbc/execute! (:datasource db) ["UPDATE asset_versions SET snapshot_json = ? WHERE kind = ? AND asset_id = ? AND version = ?"
                                         (json/write-str historic) "drawing" "history-junction" 1])
        (store/create-branch-preview-record! db "history-junction" 2 "legacy" draft-id "草稿" events)
        (let [report (store/branch-preview-stream-history db "history-junction" draft-id)]
          (is (:junction_history_checked report))
          (is (= [1] (get-in report [:junction_matches 0 :versions])))
          (is (= "in" (get-in report [:junction_port_matches 0 :port_id])))
          (is (:stream_history_checked report)))
        (jdbc/execute! (:datasource db) ["UPDATE asset_versions SET snapshot_json = ? WHERE kind = ? AND asset_id = ? AND version = ?"
                                         (json/write-str (assoc-in historic ["case" "schema_version"] "9.0.0")) "drawing" "history-junction" 1])
        (let [incomplete (store/branch-preview-stream-history db "history-junction" draft-id)
              precheck (:history_precheck (store/get-branch-application-preview db "history-junction" draft-id))]
          (is (= "conflict" (:status precheck)))
          (is (false? (:complete precheck)))
          (is (false? (:junction_history_checked incomplete)))
          (is (false? (:stream_history_checked incomplete))))
        (jdbc/execute! (:datasource db) ["UPDATE asset_versions SET snapshot_json = ? WHERE kind = ? AND asset_id = ? AND version = ?"
                                         (json/write-str (-> historic (assoc-in ["case" "schema_version"] "9.0.0")
                                                             (assoc-in ["case" "junctions"] []))) "drawing" "history-junction" 1])
        (let [precheck (:history_precheck (store/get-branch-application-preview db "history-junction" draft-id))]
          (is (= "incomplete" (:status precheck)))
          (is (false? (:complete precheck)))
          (is (= 2 (:head_version (store/get-version db "drawing" "history-junction" 2)))))))))

(deftest junction-history-excludes-other-explicit-shared-models
  (with-db
    (fn [db]
      (let [content (snapshot)
            sheet (fn [id] {"id" id "kind" "pfd" "title" id "drawing_number" "" "revision" "" "scale" "" "date" ""
                            "drawn_by" "" "checked_by" "" "approved_by" "" "description" "" "snapshot" content})
            snap (assoc content "drawing_book" {"schema_version" "1.0.0" "active_id" "s1"
                        "project" {"company" "" "project_name" "" "project_number" "" "client" "" "discipline" ""}
                        "sheets" [(sheet "s1") (sheet "s2")]})
            junction {"id" "J1" "name" "模拟历史" "source" {"origin" "unknown" "source_reference" nil}
                      "ports" [{"id" "IN" "direction" "in"}]}]
        (store/create-asset! db "drawing" "shared-j-history" "合成" snap "初始" nil {"s1" "a" "s2" "b"})
        (let [first-draft (:draft (store/get-shared-model-revision db "shared-j-history" 1))]
          (store/save-version! db "drawing" "shared-j-history" 1 snap "第二版")
          (store/create-branch-preview-record! db "shared-j-history" 2 "s1" draft-id "草稿" [(apply-event (add-junction))])
          (let [other (-> first-draft (assoc-in ["models" "b" "schema_version"] "0.3.0")
                          (assoc-in ["models" "b" "junctions"] [junction]))
                own (-> other (assoc-in ["models" "a" "schema_version"] "0.3.0")
                        (assoc-in ["models" "a" "junctions"] [junction]))
                inject (fn [draft] (jdbc/execute! (:datasource db) ["UPDATE shared_model_revisions SET draft_json = ? WHERE drawing_id = ? AND version = ?"
                                                                    (json/write-str draft) "shared-j-history" 1]))]
            ;; 仅向隔离历史注入未来结构，验证不同显式模型不互相推断。
            (inject other)
            (is (empty? (:junction_matches (store/branch-preview-stream-history db "shared-j-history" draft-id))))
            (inject own)
            (let [report (store/branch-preview-stream-history db "shared-j-history" draft-id)]
              (is (= [1] (get-in report [:junction_matches 0 :versions])))
              (is (= [1] (get-in report [:junction_port_matches 0 :versions])))
              (is (= 2 (:head_version (store/get-version db "drawing" "shared-j-history" 2)))))))))))

(deftest malformed-historical-identities-never-report-complete
  (let [source (base) candidate (:candidate (draft/replay source [(apply-event (add-junction))]))
        invalid [(assoc source "streams" [])
                 (assoc source "streams" [{"id" "same"} {"id" "SAME"}])
                 (assoc candidate "junctions" "not-an-array")
                 (assoc-in candidate ["junctions" 0 "ports"] [{"id" "in"} {"id" "IN"}])
                 (assoc-in candidate ["junctions" 0 "id"] "invalid/id")]]
    (doseq [model invalid]
      (is (false? (:junction_history_checked (history/check source candidate [{:version 1 :models [model]}])))))))

(deftest saved-branch-draft-tables-are-labeled-and-do-not-create-versions
  (with-db
    (fn [db]
      (let [snap (snapshot) source (get snap "case") target (get-in source ["streams" 0 "to"])
            provenance {"origin" "manual" "source_reference" "合成依据"}
            stream {"id" "branch-a" "name" "合成物流" "from" {"junction_id" "j1" "port_id" "out"} "to" target
                    "temperature_k" nil "pressure_pa_abs" nil "mass_flow_kg_h" nil "mass_fractions" nil
                    "field_provenance" {"name" provenance "from" provenance "to" provenance}}
            events [(apply-event (add-junction) {"action" "reconnect" "stream_id" "feed" "side" "to"
                                                 "endpoint" {"junction_id" "j1" "port_id" "in"} "reason" "合成重连"}
                                 {"action" "add-stream" "stream" stream})
                    (apply-event {"action" "change-stream-composition" "id" "feed"
                                  "fractions" {"methanol" 0.12345678901234566 "water" 0.8765432109876543}
                                  "reason" "合成高精度组成"})]
            app (web/handler db)
            url (str "/api/drawings/draft-table/branch-drafts/" draft-id "/tables-preview")
            get! (fn [path] (app {:request-method :get :uri path}))]
        (store/create-asset! db "drawing" "draft-table" "合成" snap "初始")
        (store/create-branch-preview-record! db "draft-table" 1 "legacy" draft-id "合成草稿" events)
        (let [response (get! url) report (json/read-str (:body response)) csv (get! (str url "/streams/csv"))]
          (is (= 200 (:status response) (:status csv)))
          (is (= "9-preview-branch" (get report "projection_version")))
          (is (= "9-preview-branch" (get-in csv [:headers "X-Aspen-Projection-Version"])))
          (is (= draft-id (get report "draft_id")))
          (is (false? (get report "stale")))
          (is (= "连接点 合成连接点 [j1 / in]" (get-in report ["streams" "rows" 0 "to"])))
          (is (re-find #"0.12345678901234566" (get-in report ["streams" "rows" 0 "mass_fractions"])))
          (is (= "人工填写 · 合成高精度组成" (get-in report ["streams" "rows" 0 "fractions_source"])))
          (is (= "无未声明组分" (get-in report ["streams" "rows" 0 "undeclared_components"])))
          (is (= "组成待定" (get-in report ["streams" "rows" 5 "undeclared_components"])))
          (is (re-find #"未声明组分" (:body csv)))
          (is (re-find #"0.8765432109876543" (:body csv)))
          (is (not (contains? report "pid_valves")))
          (is (re-find #"支路草稿预览" (:body csv)))
          (is (re-find #"未修改正式图纸，未工程审核" (:body csv)))
          (is (re-find #"连接点 合成连接点 \[j1 / out\]" (:body csv)))
          (let [xlsx (get! (str url ".xlsx"))]
            (is (= 200 (:status xlsx)))
            (is (= "9-preview-branch" (get-in xlsx [:headers "X-Aspen-Projection-Version"])))
            (is (= "4" (get-in xlsx [:headers "X-Aspen-Workbook-Version"])))
            (with-open [book (org.apache.poi.xssf.usermodel.XSSFWorkbook. (:body xlsx))]
              (is (= ["版本信息" "设备表" "物流表"] (mapv #(.getSheetName book %) (range (.getNumberOfSheets book)))))
              (is (= "支路草稿预览，未修改正式图纸，未工程审核" (.getStringCellValue (.getCell (.getRow (.getSheet book "版本信息") 4) 1))))
              (is (= "连接点 合成连接点 [j1 / in]" (.getStringCellValue (.getCell (.getRow (.getSheet book "物流表") 4) 4))))
              (is (re-find #"0.12345678901234566" (.getStringCellValue (.getCell (.getRow (.getSheet book "物流表") 4) 8))))))
          (is (= 404 (:status (get! (str url "/unknown/csv")))))
          (is (= snap (:snapshot (store/get-version db "drawing" "draft-table" 1))))
          (store/save-version! db "drawing" "draft-table" 1 snap "新版本")
          (is (true? (get (json/read-str (:body (get! url))) "stale")))
          (is (= 409 (:status (get! (str url "/streams/csv")))))
          (is (= 409 (:status (get! (str url ".xlsx")))))
          (is (= 2 (:head_version (store/get-version db "drawing" "draft-table" 1)))))))))

(deftest unsupported-branch-versions-cannot-reach-dxf-export-inspection-or-apply
  (with-db
    (fn [db]
      (let [snap (snapshot) branch (-> snap (assoc-in ["case" "schema_version"] "0.3.0")
                                       (assoc-in ["case" "junctions"] []))
            app (web/handler db)
            request (fn [operation] (app {:request-method :post :uri (str "/api/dxf/" operation)
                                          :headers {"content-type" "application/json"}
                                          :body (java.io.ByteArrayInputStream.
                                                 (.getBytes (json/write-str {"drawing_id" "dxf-guard" "version" 1 "base64" ""}) "UTF-8"))}))]
        (store/create-asset! db "drawing" "dxf-guard" "合成" snap "初始")
        ;; 仅模拟未来数据绕过当前正式契约时的防护，不声称 0.3 已被支持。
        (jdbc/execute! (:datasource db) ["UPDATE asset_versions SET snapshot_json = ? WHERE kind = ? AND asset_id = ? AND version = ?"
                                         (json/write-str branch) "drawing" "dxf-guard" 1])
        (doseq [operation ["export" "inspect" "apply"]]
          (let [response (request operation)]
            (is (= 422 (:status response)))
            (is (re-find #"暂不支持支路" (get-in (json/read-str (:body response)) ["error" "message"])))))
        (is (= 1 (:head_version (store/get-version db "drawing" "dxf-guard" 1))))))))

(deftest junction-provenance-distinguishes-unknown-from-unsubstantiated-claims
  (let [source (base) add (add-junction)
        manual (-> add (assoc-in ["junction" "source" "origin"] "manual")
                   (assoc-in ["junction" "source" "source_reference"] "人工记录 A"))]
    (is (= "unknown" (get-in (draft/replay source [(apply-event add)]) [:candidate "junctions" 0 "source" "origin"])))
    (is (= "人工记录 A" (get-in (draft/replay source [(apply-event manual)]) [:candidate "junctions" 0 "source" "source_reference"])))
    (doseq [bad [(assoc-in manual ["junction" "source" "source_reference"] nil)
                 (assoc-in manual ["junction" "source" "source_reference"] " ")
                 (assoc-in manual ["junction" "source" "origin"] "aspen-export")]]
      (if (= "aspen-export" (get-in bad ["junction" "source" "origin"]))
        (is (= "aspen-export" (get-in (draft/replay source [(apply-event bad)]) [:candidate "junctions" 0 "source" "origin"])))
        (is (thrown? clojure.lang.ExceptionInfo (draft/replay source [(apply-event bad)])))))))

(deftest historic-unsubstantiated-junction-source-is-frozen
  (with-db
    (fn [db]
      (let [events [(apply-event (assoc-in (add-junction) ["junction" "source" "origin"] "manual"))]
            original topology/check-complete-candidate]
        (store/create-asset! db "drawing" "old-origin" "合成" (snapshot) "初始")
        (let [old (with-redefs [draft/replay-version "1.7.0"
                                topology/check-complete-candidate
                                (fn [candidate]
                                  (original (update candidate "junctions"
                                                    #(mapv (fn [j] (if (= "manual" (get-in j ["source" "origin"]))
                                                                    (assoc-in j ["source" "origin"] "unknown") j)) %))))]
                    (store/create-branch-preview-record! db "old-origin" 1 "legacy" draft-id "旧来源" events))
              frozen (store/get-branch-preview-record db "old-origin" draft-id)]
          (is (false? (:replay_verified frozen)))
          (is (= (:candidate old) (:candidate frozen)))
          (is (= events (:events frozen))))))))

(deftest draft-http-rejects-manual-origin-without-an-explicit-reference
  (with-db
    (fn [db]
      (let [snap (snapshot) app (web/handler db)
            body {"page_id" "legacy" "client_draft_id" draft-id "name" "来源测试"
                  "events" [(apply-event (assoc-in (add-junction) ["junction" "source" "origin"] "manual"))]}
            post (fn [value] (app {:request-method :post :uri "/api/drawings/origin-http/versions/1/branch-drafts"
                                   :headers {"content-type" "application/json"}
                                   :body (java.io.ByteArrayInputStream. (.getBytes (json/write-str value) "UTF-8"))}))]
        (store/create-asset! db "drawing" "origin-http" "合成" snap "初始")
        (is (= 422 (:status (post body))))
        (is (empty? (store/list-branch-preview-records db "origin-http")))
        (is (= 201 (:status (post (assoc-in body ["events" 0 "operations" 0 "junction" "source" "source_reference"] "人工依据")))))
        (is (= snap (:snapshot (store/get-version db "drawing" "origin-http" 1))))))))

(deftest design-rule-branch-replay-freezes-basis-and-gates-old-client
  (with-db
    (fn [db]
      (let [original (snapshot)
            op {"action" "change-drawing-rule" "field" "require_equipment_design_conditions" "value" true "reason" "合成项目规则"}
            event (apply-event op)
            old-capabilities "branch_unit_positions=1&branch_field_edits=1&branch_boundary_edits=1&branch_unit_edits=1&branch_unit_removal=1&branch_unit_ports=1&branch_unit_design=1&branch_drawing_rules=1"]
        (store/create-asset! db "drawing" "branch-design-rule" "合成" original "初始")
        (store/create-branch-preview-record! db "branch-design-rule" 1 "legacy" draft-id "草稿" [event])
        (let [app (web/handler db nil) uri (str "/api/drawings/branch-design-rule/branch-drafts/" draft-id)
              request (fn [query] (json/read-str (:body (app {:request-method :get :uri uri :query-string query}))))]
          (is (false? (get (request old-capabilities) "replay_verified")))
          (is (true? (get (request (str old-capabilities "&branch_equipment_design_rule=1")) "replay_verified"))))
        (let [saved (store/experimental-commit-branch-draft! db "branch-design-rule" draft-id 1)
              report (store/get-drawing-evidence db "branch-design-rule" 2)]
          (is (true? (get-in saved [:snapshot "case" "drawing_rules" "require_equipment_design_conditions"])))
          (is (some #(= "DESIGN_TEMPERATURE_PENDING" (get % "code")) (get-in report [:evidence "issues"])))
          (is (some #(= "DESIGN_PRESSURE_PENDING" (get % "code")) (get-in report [:evidence "issues"])))
          (is (false? (:reconstructed report)))
          (is (= original (:snapshot (store/get-version db "drawing" "branch-design-rule" 1)))))
        (is (thrown? clojure.lang.ExceptionInfo (draft/replay (base) [(apply-event (assoc op "reason" ""))])))))))

(deftest replay-version-121-remains-compatible
  (with-db
    (fn [db]
      (store/create-asset! db "drawing" "old121" "合成" (snapshot) "初始")
      (with-redefs [draft/replay-version "1.21.0"]
        (store/create-branch-preview-record! db "old121" 1 "legacy" draft-id "旧草稿"
          [(apply-event {"action" "change-drawing-rule" "field" "require_stream_tags" "value" true "reason" "依据"})]))
      (let [record (store/get-branch-preview-record db "old121" draft-id)]
        (is (:replay_verified record))
        (is (= "1.21.0" (:replay_version record)))
        (is (= "1.24.0" (:current_replay_version record)))))))
