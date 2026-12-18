(ns aspen-to-pid.drawing-book-test
  "多图页的契约、版本、导入与审核记录保护。"
  (:require [aspen-to-pid.contract :as contract]
            [aspen-to-pid.evidence :as evidence]
            [aspen-to-pid.shared-model :as shared-model]
            [aspen-to-pid.ai-edit.shared :as edit-shared]
            [aspen-to-pid.reimport-plan :as reimport-plan]
            [aspen-to-pid.reimport-draft :as reimport-draft]
            [aspen-to-pid.reimport-audit :as reimport-audit]
            [aspen-to-pid.reimport-provenance :as reimport-provenance]
            [aspen-to-pid.dxf :as dxf]
            [aspen-to-pid.dxf-import-state :as dxf-state]
            [aspen-to-pid.sheet-snapshot :as sheet-snapshot]
            [aspen-to-pid.csv-import-state :as csv-state]
            [aspen-to-pid.reimport-server-state :as server-state]
            [aspen-to-pid.pid :as pid] [aspen-to-pid.pid-copy :as pid-copy]
            [aspen-to-pid.store :as store]
            [aspen-to-pid.repository :as repo]
            [aspen-to-pid.web :as web]
            [clojure.data.json :as json]
            [clojure.set]
            [clojure.string :as str]
            [clojure.java.io :as io]
            [next.jdbc :as jdbc]
            [migratus.core :as migratus]
            [clojure.test :refer [deftest is]]))

(deftest shared-model-editing-rejects-future-branches-even-if-contract-widens
  (let [model (json/read-str (slurp "fixtures/synthetic/fine-methanol-water.json"))
        edits [(fn [draft candidate] (shared-model/add-unit-model-draft draft "m" candidate))
               (fn [draft candidate] (shared-model/remove-unit-model-draft draft "m" candidate))
               (fn [draft candidate] (shared-model/change-port-model-draft draft "m" candidate "add"))
               (fn [draft candidate] (shared-model/change-stream-model-draft draft "m" candidate "add"))
               (fn [draft candidate] (shared-model/change-port-geometry-model-draft draft "m" candidate))
               (fn [draft candidate] (shared-model/change-unit-type-model-draft draft "m" candidate))
               (fn [draft candidate] (shared-model/reconnect-model-draft draft "m" candidate))
               (fn [draft candidate] (shared-model/update-model-draft draft "m" candidate))]
        unsupported [(assoc model "schema_version" "0.3.0" "junctions" [])
                     (assoc model "schema_version" "0.2.0" "junctions" [])
                     (assoc-in model ["streams" 0 "to"] {"junction_id" "j" "port_id" "p"})
                     (assoc model "schema_version" "9.0.0")]]
    (with-redefs [contract/valid-case? (constantly true)]
      (doseq [bad unsupported [old candidate] [[bad model] [model bad]] edit edits]
        (let [draft {"models" {"m" old}}]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"不支持此工艺模型版本或连接点" (edit draft candidate)))
          (is (= old (get-in draft ["models" "m"]))))))))

(deftest reimport-does-not-downgrade-future-branch-models
  (let [model (json/read-str (slurp "fixtures/synthetic/fine-methanol-water.json"))]
    (with-redefs [contract/valid-case? (constantly true)]
      (doseq [bad [(assoc model "schema_version" "0.3.0" "junctions" [])
                   (assoc model "schema_version" "0.2.0" "junctions" [])
                   (assoc-in model ["streams" 0 "to"] {"junction_id" "j" "port_id" "p"})
                   (assoc model "schema_version" "9.0.0")]]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"不符合数据契约" (reimport-plan/structural-plan bad model)))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"不符合数据契约" (reimport-plan/structural-plan model bad))))
      (is (map? (reimport-plan/structural-plan model model))))))

(defn- base []
  {"case" (json/read-str (slurp "fixtures/synthetic/fine-methanol-water.json"))
   "positions" {} "routes" {} "pid" nil "label_offsets" {}
   "symbols" [{"id" "t" "kind" "distillation-column" "name" "塔" "shape" "rect" "color" "#ffffff" "source" "测试"}
              {"id" "h" "kind" "heat-exchanger" "name" "换热器" "shape" "rect" "color" "#ffffff" "source" "测试"}
              {"id" "p" "kind" "pump" "name" "泵" "shape" "rect" "color" "#ffffff" "source" "测试"}
              {"id" "v" "kind" "vessel" "name" "容器" "shape" "rect" "color" "#ffffff" "source" "测试"}
              {"id" "o" "kind" "other" "name" "其他" "shape" "rect" "color" "#ffffff" "source" "测试"}]
   "mapping" {"distillation-column" "t" "heat-exchanger" "h" "pump" "p" "vessel" "v" "other" "o"}})

(defn- disconnect-distillate [model]
  (-> model (assoc "schema_version" "0.2.0")
      (assoc-in ["streams" 1 "field_provenance" "to"]
                {"origin" "manual" "original_origin" "unknown"
                 "original_json" (json/write-str (get-in model ["streams" 1 "to"]))})
      (assoc-in ["streams" 1 "to"] nil)))

(defn- sheet [id kind content]
  {"id" id "kind" kind "title" "示例" "drawing_number" "" "revision" "" "scale" "" "date" ""
   "drawn_by" "" "checked_by" "" "approved_by" "" "description" "" "snapshot" content})

(defn- snapshot []
  (let [content (base)]
    (assoc content "drawing_book" {"schema_version" "1.0.0" "active_id" "s1"
                                   "project" {"company" "" "project_name" "测试" "project_number" "" "client" "" "discipline" ""}
                                   "sheets" [(sheet "s1" "pfd" content) (sheet "s2" "pid" content)]})))

(defn- code-of [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:error/code (ex-data e)))))

(defn- with-database [f]
  (let [dir (.toFile (java.nio.file.Files/createTempDirectory "aspen-book-test" (make-array java.nio.file.attribute.FileAttribute 0)))]
    (try (f (store/open-database! (.getPath (io/file dir "test.sqlite"))))
         (finally (doseq [item (reverse (file-seq dir))] (io/delete-file item true))))))

(deftest branch-book-upgrade-report-preserves-saved-pages-and-explicit-bindings
  (with-database
    (fn [db]
      (let [pid-data (-> (pid/proposals {:version 1 :snapshot (base)})
                         (assoc-in ["items" 0 "status"] "confirmed")
                         (assoc-in ["items" 0 "reviewer"] "测试人员"))
            original (assoc-in (snapshot) ["drawing_book" "sheets" 1 "snapshot" "pid"] pid-data)
            _ (store/create-asset! db "drawing" "book-upgrade" "合成" original "初始")
            plan (store/create-model-migration-plan! db "book-upgrade" 1 {"s1" "model-a" "s2" "model-a"})
            _ (store/commit-model-migration! db "book-upgrade" 1 (:id plan))
            _ (store/create-asset! db "drawing" "book-legacy" "旧单图" (base) "初始")
            ambiguous (update (get original "case") "components" conj
                              (assoc (first (get-in original ["case" "components"])) "id" "METHANOL"))
            ambiguity-book (-> original (assoc "case" ambiguous)
                               (assoc-in ["drawing_book" "sheets" 0 "snapshot" "case"] ambiguous))
            _ (store/create-asset! db "drawing" "book-ambiguity" "歧义图册" ambiguity-book "初始")
            handler (web/handler db)
            get-report (fn [id version] (handler {:request-method :get :uri (str "/api/drawings/" id "/versions/" version "/branch-book-upgrade-preview")}))
            response (get-report "book-upgrade" 2) result (json/read-str (:body response))
            old (json/read-str (:body (get-report "book-upgrade" 1)))
            legacy (json/read-str (:body (get-report "book-legacy" 1)))
            ambiguity (json/read-str (:body (get-report "book-ambiguity" 1)))]
        (is (= 200 (:status response)))
        (is (= "no-store" (get-in response [:headers "Cache-Control"])))
        (is (= "shared" (get result "binding_scope")))
        (is (= ["s1" "s2"] (mapv #(get % "sheet_id") (get result "pages"))))
        (is (= ["model-a" "model-a"] (mapv #(get % "model_id") (get result "pages"))))
        (is (= [0 (count (get pid-data "items"))] (mapv #(get % "pid_candidate_count") (get result "pages"))))
        (is (= [0 1] (mapv #(get % "pid_decision_count") (get result "pages"))))
        (is (every? #(zero? (get-in % ["report" "inferred_connections"])) (get result "pages")))
        (is (= "independent" (get old "binding_scope")))
        (is (= 2 (get old "head_version")))
        (is (= ["legacy"] (mapv #(get % "sheet_id") (get legacy "pages"))))
        (is (= [true false] (mapv #(get-in % ["report" "identity_ambiguous"]) (get ambiguity "pages"))))
        (is (= "components" (get-in ambiguity ["pages" 0 "report" "issues" 0 "scope"])))
        (is (not (contains? result "candidate")))
        (is (= original (:snapshot (store/get-version db "drawing" "book-upgrade" 2))))
        (is (= 2 (:head_version (store/get-version db "drawing" "book-upgrade" 2))))))))

(deftest structural-reimport-dependencies-do-not-imply-a-valid-commit
  (let [old (get (base) "case")
        feed (first (get old "streams"))
        new-unit {"id" "mix-new" "name" "合成新增设备" "type" "other"
                  "ports" [{"id" "in" "direction" "in"} {"id" "out" "direction" "out"}]}
        bridge (assoc feed "id" "bridge" "name" "合成中间物流"
                      "from" {"unit_id" "mix-new" "port_id" "out"})
        incoming (-> old (update "units" conj new-unit)
                     (assoc-in ["streams" 0 "to"] {"unit_id" "mix-new" "port_id" "in"})
                     (update "streams" conj bridge))
        _ (is (contract/valid-case? incoming))
        plan (reimport-plan/structural-plan old incoming)
        ops (into {} (map (juxt :key identity) (:operations plan)))
        missing (reimport-plan/check-dependencies plan ["stream:endpoint:feed:to"])
        all (reimport-plan/check-dependencies plan (mapv :key (:operations plan)))
        candidate (reimport-plan/preview-selected-structure old incoming (mapv :key (:operations plan)))
        blocked (reimport-plan/preview-selected-structure old incoming ["stream:endpoint:feed:to"])
        reverse-plan (reimport-plan/structural-plan incoming old)
        reverse-ops (into {} (map (juxt :key identity) (:operations reverse-plan)))]
    (is (= #{"unit:add:mix-new" "stream:add:bridge" "stream:endpoint:feed:to"
             "stream:field:bridge:mass_flow_kg_h" "stream:field:bridge:mass_fractions"} (set (keys ops))))
    (is (= ["stream:endpoint:feed:to" "unit:add:mix-new"] (:depends_on (get ops "stream:add:bridge"))))
    (is (= ["unit:add:mix-new"] (:depends_on (get ops "stream:endpoint:feed:to"))))
    (is (= [{:operation "stream:endpoint:feed:to" :dependency "unit:add:mix-new"}] (:missing missing)))
    (is (empty? (:missing all)))
    (is (true? (:model_valid candidate)))
    (is (= incoming (:candidate candidate)))
    (is (nil? (:model_valid blocked)))
    (is (nil? (:candidate blocked)))
    (is (.contains (:note all) "不能据此提交"))
    (is (= ["stream:endpoint:feed:to" "stream:remove:bridge"] (:depends_on (get reverse-ops "unit:remove:mix-new"))))
    (is (= :invalid (code-of #(reimport-plan/check-dependencies plan ["not-in-plan"]))))
    (is (= :invalid (code-of #(reimport-plan/check-dependencies plan ["unit:add:mix-new" "unit:add:mix-new"]))))
    (is (= :invalid (code-of #(reimport-plan/structural-plan old (assoc incoming "case_id" "other-case")))))
    (is (= feed (first (get old "streams"))))))

(deftest shared-source-preview-exposes-only-read-only-structural-dependencies
  (with-database
    (fn [db]
      (let [original (snapshot)
            _ (store/create-asset! db "drawing" "structure-preview" "测试" original "初始")
            plan (store/create-model-migration-plan! db "structure-preview" 1 {"s1" "a" "s2" "a"})
            _ (store/commit-model-migration! db "structure-preview" 1 (:id plan))
            old (get original "case") feed (first (get old "streams"))
            added {"id" "mix-new" "name" "合成新增设备" "type" "other"
                   "ports" [{"id" "in" "direction" "in"} {"id" "out" "direction" "out"}]}
            bridge (assoc feed "id" "bridge" "name" "合成中间物流" "from" {"unit_id" "mix-new" "port_id" "out"})
            incoming (-> old (update "units" conj added)
                         (assoc-in ["streams" 0 "to"] {"unit_id" "mix-new" "port_id" "in"})
                         (update "streams" conj bridge))
            handler (web/handler db)
            post (fn [model]
                   (handler {:request-method :post
                             :uri "/api/drawings/structure-preview/versions/2/shared-models/a/reimport-file-preview"
                             :headers {"content-type" "application/json"}
                             :body (io/input-stream (.getBytes (json/write-str model) "UTF-8"))}))
            response (post incoming)
            data (json/read-str (:body response))
            check (fn [selection sha]
                    (handler {:request-method :post
                              :uri "/api/drawings/structure-preview/versions/2/shared-models/a/reimport-file-preview"
                              :headers (cond-> {"content-type" "application/json" "x-structural-selection" selection}
                                         sha (assoc "x-source-sha256" sha))
                              :body (io/input-stream (.getBytes (json/write-str incoming) "UTF-8"))}))
            missing-response (check "stream:endpoint:feed:to" (get data "file_sha256"))
            missing (json/read-str (:body missing-response))
            all-response (check "unit:add:mix-new,stream:add:bridge,stream:endpoint:feed:to" (get data "file_sha256"))
            all (json/read-str (:body all-response))
            items (into {} (map (fn [item] [(get item "key") item]) (get-in data ["structural_plan" "items"])))
            other (json/read-str (:body (post (assoc incoming "case_id" "other-case"))))]
        (is (= 200 (:status response)))
        (is (= 5 (get-in data ["structural_plan" "total"])))
        (is (false? (get-in data ["structural_plan" "unrepresented_differences" "any_difference"])))
        (is (= 200 (:status missing-response)))
        (is (= [{"operation" "stream:endpoint:feed:to" "dependency" "unit:add:mix-new"}]
               (get-in missing ["selection_check" "missing"])))
        (is (empty? (get-in all ["selection_check" "missing"])))
        (is (true? (get-in all ["selection_check" "model_valid"])))
        (is (true? (get-in all ["book_preview" "available"])))
        (is (true? (get-in all ["book_preview" "provenance_prepared"])))
        (is (= 3 (get-in all ["audit_preview" "total"])))
        (is (= #{"/units/3" "/streams/5" "/streams/0/to"} (set (map #(get % "source_path") (get-in all ["audit_preview" "items"])))))
        (is (nil? (get data "audit_preview")))
        (is (false? (get-in missing ["book_preview" "available"])))
        (is (not (contains? (get all "book_preview") "draft")))
        (is (= ["s1" "s2"] (mapv #(get % "sheet_id") (get all "selected_page_impacts"))))
        (is (true? (get-in all ["selected_page_impacts" 0 "binding_check" "checked"])))
        (is (nil? (get-in missing ["selected_page_impacts" 0 "binding_check"])))
        (is (nil? (get data "selected_page_impacts")))
        (is (nil? (get-in missing ["selection_check" "model_valid"])))
        (is (not (contains? (get all "selection_check") "candidate")))
        (is (= 409 (:status (check "unit:add:mix-new" nil))))
        (is (= 422 (:status (check "unknown" (get data "file_sha256")))))
        (is (= 422 (:status (check "unit:add:mix-new,unit:add:mix-new" (get data "file_sha256")))))
        (is (= ["stream:endpoint:feed:to" "unit:add:mix-new"] (get-in items ["stream:add:bridge" "depends_on"])))
        (is (= ["unit:add:mix-new"] (get-in items ["stream:endpoint:feed:to" "depends_on"])))
        (is (seq (get-in data ["structural_plan" "unverified"])))
        (is (nil? (get other "structural_plan")))
        (is (false? (get other "case_id_matches")))
        (is (= 2 (:version (store/get-version db "drawing" "structure-preview" nil))))))))

(deftest structural-reimport-port-dependencies-and-identity-conflicts
  (let [old (get (base) "case")
        feed-port (first (get-in old ["units" 0 "ports"]))
        incoming (-> old
                     (update-in ["units" 0 "ports"] #(conj (vec (rest %)) (assoc feed-port "id" "feed-new")))
                     (assoc-in ["streams" 0 "to" "port_id"] "feed-new"))
        _ (is (contract/valid-case? incoming))
        ops (into {} (map (juxt :key identity) (:operations (reimport-plan/structural-plan old incoming))))
        extra (update old "units" conj {"id" "COLUMN-01" "name" "合成设备" "type" "other"
                                         "ports" [{"id" "in" "direction" "in"}]})
        conflict (reimport-plan/structural-plan old extra)]
    (is (= ["port:add:column-01:feed-new"] (:depends_on (get ops "stream:endpoint:feed:to"))))
    (is (= ["stream:endpoint:feed:to"] (:depends_on (get ops "port:remove:column-01:feed"))))
    (is (= [{:object_type "unit" :ids ["COLUMN-01" "column-01"]}] (:case_insensitive_identity_conflicts conflict)))
    (is (seq (:unverified conflict)))))

(deftest structural-reimport-requires-freeing-occupied-ports
  (let [old (-> (get (base) "case") (assoc-in ["provenance" "origin"] "manual")
                (assoc-in ["simulation" "run_status"] "unknown"))
        feed-to (get-in old ["streams" 0 "to"])
        second-to (get-in old ["streams" 1 "to"])
        incoming (-> old (assoc-in ["streams" 0 "to"] second-to)
                     (assoc-in ["streams" 1 "to"] feed-to))
        _ (is (and (contract/valid-case? old) (contract/valid-case? incoming)))
        plan (reimport-plan/structural-plan old incoming)
        ops (into {} (map (juxt :key identity) (:operations plan)))
        feed "stream:endpoint:feed:to" other "stream:endpoint:distillate:to"]
    (is (= [other] (:depends_on (get ops feed))))
    (is (= [feed] (:depends_on (get ops other))))
    (is (= [{:operation feed :dependency other}] (:missing (reimport-plan/check-dependencies plan [feed]))))
    (is (empty? (:missing (reimport-plan/check-dependencies plan [feed other]))))))

(deftest structural-reimport-checks-temporary-partial-model-without-writing
  (let [old (get (base) "case")
        incoming (-> old
                     (update "components" (fn [items] (filterv #(not= "water" (get % "id")) items)))
                     (update "streams" (fn [items] (mapv #(assoc % "mass_fractions" {"methanol" 1.0}) items))))
        _ (is (contract/valid-case? incoming))
        plan (reimport-plan/structural-plan old incoming)
        operations (into {} (map (juxt :key identity) (:operations plan)))
        removed (reimport-plan/preview-selected-structure old incoming ["component:remove:water"])
        partial (reimport-plan/preview-selected-structure old incoming ["stream:field:feed:mass_fractions"])
        complete (reimport-plan/preview-selected-structure old incoming (mapv :key (:operations plan)))
        reverse (reimport-plan/structural-plan incoming old)
        reverse-operations (into {} (map (juxt :key identity) (:operations reverse)))]
    (is (= 5 (count (:depends_on (get operations "component:remove:water")))))
    (is (= 5 (count (:missing removed))))
    (is (nil? (:candidate removed)))
    (is (false? (:model_valid partial)))
    (is (some #(= "/units[id=column-01]" (:path %)) (get-in partial [:model_diagnostics :items])))
    (is (nil? (:model_diagnostics complete)))
    (is (true? (:model_valid complete)))
    (is (= incoming (:candidate complete)))
    (is (= ["component:add:water"] (:depends_on (get reverse-operations "stream:field:feed:mass_fractions"))))
    (is (= 2 (count (get old "components"))))
    (is (.contains (:note complete) "不能仅凭"))))

(deftest structural-preview-protects-manual-conditions-and-source-index
  (let [old (-> (get (base) "case") (assoc "schema_version" "0.2.0")
                (assoc-in ["streams" 0 "temperature_k"] 300)
                (assoc-in ["streams" 0 "field_provenance" "temperature_k"] {"origin" "manual" "source_reference" "人工测试"}))
        incoming (-> old (assoc-in ["streams" 0 "temperature_k"] 310)
                     (update "streams" #(vec (reverse %))))
        plan (reimport-plan/structural-plan old incoming)
        operation (first (filter #(= "stream:field:feed:temperature_k" (:key %)) (:operations plan)))
        preview (reimport-plan/preview-selected-structure old incoming [(:key operation)])]
    (is (= "manual" (:previous_origin operation)))
    (is (true? (:protected operation)))
    (is (= 4 (:source_index operation)))
    (is (= [300 310] [(:before operation) (:after operation)]))
    (is (true? (:model_valid preview)))
    (is (= 300 (get-in old ["streams" 0 "temperature_k"])))
    (is (.contains (:note preview) "字段来源"))))

(deftest process-difference-pages-are-complete-and-stable
  (let [before {"units" (mapv (fn [i] {"id" (str "u" i) "name" "原值"}) (range 53))}
        after {"units" (vec (reverse (mapv (fn [unit] (assoc unit "name" "新值")) (get before "units"))))}
        p1 (evidence/process-differences-page before after 0 20)
        p2 (evidence/process-differences-page before after 20 20)
        p3 (evidence/process-differences-page before after 40 20)
        beyond (evidence/process-differences-page before after 100 20)
        paths (mapv :path (concat (:items p1) (:items p2) (:items p3)))]
    (is (= [20 20 13] (mapv #(count (:items %)) [p1 p2 p3])))
    (is (= [20 40 nil] (mapv :next_offset [p1 p2 p3])))
    (is (= 53 (count (set paths))))
    (is (= (:items p1) (:items (evidence/process-differences-page before after 0 20))))
    (is (true? (:any_difference beyond)))
    (is (empty? (:items beyond)))
    (is (false? (:any_difference (evidence/process-differences-page before before 0 20))))
    (is (= {:items (:items p1) :truncated true} (evidence/process-differences before after)))
    (is (= :invalid (code-of #(evidence/process-differences-page before after -1 20))))))

(deftest shared-reimport-file-preview-checks-exact-bytes-and-never-writes
  (with-database
    (fn [db]
      (let [pid-data (-> (pid/proposals {:version 1 :snapshot (base)})
                         (assoc-in ["items" 0 "status"] "confirmed")
                         (assoc-in ["items" 0 "reviewer"] "测试人员"))
            original (assoc-in (snapshot) ["drawing_book" "sheets" 1 "snapshot" "pid"] pid-data)
            _ (store/create-asset! db "drawing" "file-preview" "测试" original "初始")
            plan (store/create-model-migration-plan! db "file-preview" 1 {"s1" "a" "s2" "a"})
            _ (store/commit-model-migration! db "file-preview" 1 (:id plan))
            handler (web/handler db)
            post (fn [bytes] (handler {:request-method :post
                                      :uri "/api/drawings/file-preview/versions/2/shared-models/a/reimport-file-preview"
                                      :headers {"content-type" "application/json"}
                                      :body (java.io.ByteArrayInputStream. bytes)}))
            post-page (fn [bytes offset sha]
                        (handler {:request-method :post
                                  :uri "/api/drawings/file-preview/versions/2/shared-models/a/reimport-file-preview"
                                  :headers (cond-> {"content-type" "application/json" "x-difference-offset" offset}
                                             sha (assoc "x-source-sha256" sha))
                                  :body (java.io.ByteArrayInputStream. bytes)}))
            many (-> (get original "case")
                     (update "streams" (fn [xs] (mapv (fn [i stream]
                                                        (assoc stream "name" (str "新物流" i) "tag" (str "S-" i)
                                                               "temperature_k" (+ 310 i) "pressure_pa_abs" (+ 100000 i))) (range) xs)))
                     (update "units" (fn [xs] (mapv (fn [i unit] (assoc unit "name" (str "新设备" i))) (range) xs))))
            many-bytes (.getBytes (json/write-str many) "UTF-8")
            first-page (json/read-str (:body (post many-bytes)))
            first-hash (get first-page "file_sha256")
            second-response (post-page many-bytes "20" first-hash)
            second-page (json/read-str (:body second-response))
            content (-> (get original "case") (assoc-in ["streams" 0 "temperature_k"] 320) (assoc "engineering_basis" {"utilities" "待核对"}))
            bytes (.getBytes (json/write-str content) "UTF-8")
            result (post bytes)
            data (json/read-str (:body result))
            same-result (post (.getBytes (json/write-str (get original "case")) "UTF-8"))
            same (json/read-str (:body same-result))
            digest (.digest (java.security.MessageDigest/getInstance "SHA-256") bytes)
            expected (apply str (map (fn [b] (format "%02x" (bit-and 0xff b))) digest))
            duplicate (post (.getBytes "{\"a\":1,\"a\":2}" "UTF-8"))
            trailing (post (.getBytes (str (json/write-str content) " {}") "UTF-8"))
            invalid (post (byte-array [(unchecked-byte 0xc3) (unchecked-byte 0x28)]))
            too-big (post (byte-array (inc (* 2 1024 1024))))]
        (is (= 200 (:status result)))
        (is (= 20 (count (get-in first-page ["differences" "items"]))))
        (is (= 20 (get-in first-page ["differences" "next_offset"])))
        (is (= 200 (:status second-response)))
        (is (= 20 (get-in second-page ["differences" "offset"])))
        (is (seq (get-in second-page ["differences" "items"])))
        (is (empty? (clojure.set/intersection (set (map #(get % "path") (get-in first-page ["differences" "items"])))
                                              (set (map #(get % "path") (get-in second-page ["differences" "items"]))))))
        (is (= 409 (:status (post-page many-bytes "20" nil))))
        (is (= 409 (:status (post-page many-bytes "20" (apply str (repeat 64 "0"))))))
        (is (= 422 (:status (post-page many-bytes "-1" first-hash))))
        (is (= expected (get data "file_sha256")))
        (is (= (alength bytes) (get data "file_size_bytes")))
        (is (= ["s1" "s2"] (mapv #(get % "sheet_id") (get data "affected_pages"))))
        (is (= [0 1] (mapv #(get % "decisions_needing_review") (get data "affected_pages"))))
        (is (= [0 0] (mapv #(get % "decisions_needing_review") (get same "affected_pages"))))
        (is (true? (get data "case_id_matches")))
        (is (= ["engineering_basis"] (get data "page_local_fields_not_compared")))
        (is (some #(= "/streams[id=feed]/temperature_k" (get % "path")) (get-in data ["differences" "items"])))
        (is (= 422 (:status duplicate)))
        (is (.contains (get-in (json/read-str (:body duplicate)) ["error" "message"]) "重复字段"))
        (is (= 422 (:status trailing)))
        (is (= 422 (:status invalid)))
        (is (= 413 (:status too-big)))
        (is (= 2 (:version (store/get-version db "drawing" "file-preview" nil))))
        (is (= original (:snapshot (store/get-version db "drawing" "file-preview" 2))))))))
(deftest shared-source-preview-ignores-cancelled-stale-and-changed-context
  (let [db {:case {:title "原模型"} :drawing_book {:active_id "s1"}
            :remote {:drawing-id "drawing-a" :drawing-base 2 :drawing-shared {:page_models {:s1 "model-a"}}}}
        ctx (server-state/context db)
        first (server-state/begin db "first")
        second (server-state/begin first "second")
        old (server-state/finish second "first" ctx {:file_sha256 "old"} nil)
        ok (server-state/finish old "second" ctx {:file_sha256 "new"} nil)
        late (server-state/finish ok "second" ctx nil "过期错误")
        cancelled (server-state/discard (server-state/begin db "third"))
        changed (assoc-in (server-state/begin db "fourth") [:case :title] "已修改")
        wrong (server-state/finish changed "fourth" ctx {:file_sha256 "stale"} nil)]
    (is (= second old))
    (is (= "new" (get-in ok [:server-reimport :result :file_sha256])))
    (is (= ok late))
    (is (= cancelled (server-state/finish cancelled "third" ctx {:file_sha256 "late"} nil)))
    (is (nil? (get-in wrong [:server-reimport :result])))
    (is (.contains (get-in wrong [:server-reimport :message]) "已变化"))
    (is (nil? (server-state/context (assoc-in db [:remote :drawing-shared] nil))))))

(deftest stale-csv-reads-cannot-replace-newer-preview
  (let [initial {:case {:case_id "c"} :drawing_book {:active_id "page-1"}}
        model (:case initial)
        a (csv-state/begin initial "a") b (csv-state/begin a "b")
        old-result (csv-state/complete b "a" model "page-1" {:digest "old"})
        old-error (csv-state/failed old-result "a" "old failure")
        completed (csv-state/complete old-error "b" model "page-1" {:digest "new"})
        late (csv-state/failed completed "b" "late failure")
        cancelled (csv-state/discard (csv-state/begin initial "c"))
        page-changed (assoc-in (csv-state/begin initial "d") [:drawing_book :active_id] "page-2")]
    (is (= b old-result))
    (is (= b old-error))
    (is (= "new" (get-in completed [:stream-csv-plan :digest])))
    (is (= completed late))
    (is (= cancelled (csv-state/complete cancelled "c" model "page-1" {:digest "discarded"})))
    (is (nil? (:stream-csv-plan (csv-state/complete page-changed "d" model "page-1" {:digest "wrong-page"}))))
    (is (nil? (:stream-csv-token (csv-state/complete page-changed "d" model "page-1" {:digest "wrong-page"}))))))

(deftest saved-baseline-follows-page-identity
  (let [saved {:case {:case_id "a"} :pid {:items [{:id "old"}]}
               :drawing_book {:active_id "a" :sheets [{:id "a" :snapshot {:case {:case_id "a"} :pid {:items [{:id "old"}]}}}
                                                      {:id "b" :snapshot {:case {:case_id "b"} :pid {:items [{:id "other"}]}}}]}}]
    (is (= "b" (get-in (sheet-snapshot/saved-content saved "b") [:case :case_id])))
    (is (= "other" (get-in (sheet-snapshot/saved-content saved "b") [:pid :items 0 :id])))
    (is (nil? (sheet-snapshot/saved-content saved "new-page")))
    (is (= {:case {:case_id "legacy"}} (sheet-snapshot/saved-content {:case {:case_id "legacy"}} "any")))
    (is (nil? (sheet-snapshot/saved-content nil "a")))))

(deftest stale-dxf-reads-and-comparisons-cannot-overwrite-new-request
  (let [initial {:remote {:drawing-id "d" :drawing-base 1}}
        context (dxf-state/context initial)
        a (dxf-state/begin initial "a")
        b (dxf-state/begin a "b")
        old-read (dxf-state/read-complete b "a" context "old-bytes")
        new-read (dxf-state/read-complete old-read "b" context "new-bytes")
        old-result (dxf-state/inspected new-read "a" context {:items [{:key "old" :classification "auto"}]})
        old-error (dxf-state/failed old-result "a" context {:error {:message "old error"}})
        result (dxf-state/inspected old-error "b" context {:items [{:key "new" :classification "auto"}]})
        later-error (dxf-state/failed result "b" context {:error {:message "late error"}})
        cancelled (dxf-state/discard new-read)
        changed (assoc-in (dxf-state/begin initial "c") [:remote :drawing-base] 2)]
    (is (= b old-read))
    (is (= "new-bytes" (get-in new-read [:dxf :encoded])))
    (is (= new-read old-result old-error))
    (is (= "accept" (get-in result [:dxf :decisions "new"])))
    (is (= result later-error))
    (is (false? (get-in cancelled [:dxf :busy?])))
    (is (= cancelled (dxf-state/inspected cancelled "b" context {:items []})))
    (is (= cancelled (dxf-state/failed cancelled "b" context {:error {:message "late"}})))
    (is (nil? (get-in (dxf-state/inspected changed "c" context {:items []}) [:dxf :report])))
    (is (re-find #"版本已变" (get-in (dxf-state/failed changed "c" context {:error {:message "old"}}) [:dxf :message])))))

(deftest dxf-supports-pfd-and-pid-versions-but-requires-matching-render
  (let [pfd (snapshot)
        pid (assoc-in pfd ["drawing_book" "active_id"] "s2")
        saved (atom pfd)
        request-version (deref (ns-resolve (quote aspen-to-pid.dxf) (quote request-version)))
        body {"drawing_id" "book-test" "version" 1}
        request {:headers {"content-type" "application/json"}
                 :body (java.io.ByteArrayInputStream. (.getBytes (json/write-str body) java.nio.charset.StandardCharsets/UTF_8))}]
    (with-redefs [store/get-version (fn [& _] {:snapshot @saved :version 1})]
      (is (= pfd (:snapshot (request-version nil body))))
      (reset! saved pid)
      (is (= pid (:snapshot (request-version nil body))))
      (is (= 422 (:status (dxf/export-dxf nil request))))
      (is (= 422 (:status (dxf/export-dwg nil request))))
      (reset! saved (base))
      (is (= (base) (:snapshot (request-version nil body)))))))

(deftest plot-preview-reads-selected-model-page-without-saving
  (let [model (base) other (assoc-in model ["case" "title"] "第二张模型页")
        saved (assoc-in (snapshot) ["drawing_book" "sheets" 1] (sheet "s2" "pfd" other))
        request (fn [body]
                  (dxf/preview-book nil {:headers {"content-type" "application/json"}
                                         :body (java.io.ByteArrayInputStream. (.getBytes (json/write-str body) "UTF-8"))}))
        geometry {"kind" "pfd" "rendered" {"plot_format" 1 "version" 2}}
        saved-ref (merge geometry {"drawing_id" "test-book" "version" 2 "sheet_id" "s2"})]
    (with-redefs-fn {#'store/get-version (fn [& _] {:snapshot saved :id "test-book" :version 2})
                     (resolve 'aspen-to-pid.dxf/worker!)
                     (fn [payload] (select-keys payload ["operation" "version" "drawing_id" "snapshot"]))}
      (fn []
        (let [result (request saved-ref) plot (json/read-str (:body result))]
          (is (= 200 (:status result)))
          (is (= ["preview-book" 2 "第二张模型页" "s2"]
                 [(get plot "operation") (get plot "version") (get-in plot ["snapshot" "case" "title"])
                  (get-in plot ["snapshot" "drawing_book" "active_id"])])))
        (let [draft (request (assoc geometry "snapshot" model))]
          (is (= 200 (:status draft)))
          (is (= 0 (get (json/read-str (:body draft)) "version"))))
        (is (= 422 (:status (request (assoc saved-ref "sheet_id" "missing")))))
        (is (= 422 (:status (request (assoc geometry "snapshot" saved)))))
        (is (= 422 (:status (request (assoc geometry "snapshot" (dissoc model "case"))))))
        (is (= 422 (:status (request (assoc saved-ref "kind" "pid")))))))))

(deftest input-file-evidence-is-versioned-per-page
  (with-database
    (fn [db]
      (let [source {"sha256" (apply str (repeat 64 "a")) "format" "contract-json" "size_bytes" 1234}
            good (-> (snapshot) (assoc "input_source" source)
                     (assoc-in ["drawing_book" "sheets" 0 "snapshot" "input_source"] source))]
        (is (nil? (contract/validate-snapshot "drawing" good)))
        (is (some? (contract/validate-snapshot "drawing" (assoc-in good ["input_source" "sha256"] "wrong"))))
        (is (some? (contract/validate-snapshot "drawing" (assoc-in good ["input_source" "size_bytes"] 2097153))))
        (is (some? (contract/validate-snapshot "drawing" (assoc-in good ["drawing_book" "sheets" 0 "snapshot" "input_source"] nil))))
        (store/create-asset! db "drawing" "source-test" "测试" good "输入")
        (is (= source (get-in (store/get-version db "drawing" "source-test" 1) [:snapshot "input_source"])))
        (is (= source (get-in (evidence/build nil good nil nil) [:pages 0 :input_source])))
        (is (nil? (get-in (evidence/build nil good nil nil) [:pages 1 :input_source])))))))

(deftest migration-preview-is-read-only-and-conservative
  (with-database
    (fn [db]
      (let [original (snapshot)
            reordered (-> original
                          (update-in ["drawing_book" "sheets" 1 "snapshot" "case" "units"] #(vec (reverse %)))
                          (assoc-in ["drawing_book" "sheets" 1 "snapshot" "case" "drawing_rules"] {"require_equipment_tags" true}))
            candidate (first (:groups (evidence/migration-preview reordered)))
            conflicting (assoc-in reordered ["drawing_book" "sheets" 1 "snapshot" "case" "streams" 0 "temperature_k"] 300)
            conflict (first (:groups (evidence/migration-preview conflicting)))
            other-case (assoc-in reordered ["drawing_book" "sheets" 1 "snapshot" "case" "case_id"] "other-case")
            separate (:groups (evidence/migration-preview other-case))
            with-pid (assoc-in reordered ["drawing_book" "sheets" 1 "snapshot" "pid"] {"items" [{"status" "confirmed"} {"status" "proposed"}]})
            pid-page (second (:pages (first (:groups (evidence/migration-preview with-pid)))))
            _ (store/create-asset! db "drawing" "migration-test" "测试" reordered "初始")
            handler (web/handler db)
            response (handler {:request-method :get :uri "/api/drawings/migration-test/versions/1/model-migration-preview"})
            report (json/read-str (:body response))]
        (is (= "candidate" (:state candidate)))
        (is (= "single" (get-in (evidence/migration-preview (base)) [:groups 0 :state])))
        (is (= 1 (:distinct_process_count candidate)))
        (is (true? (:drawing_rules_differ candidate)))
        (is (= "conflict" (:state conflict)))
        (is (= 2 (:distinct_process_count conflict)))
        (is (= "s1" (:reference_page_id conflict)))
        (is (= "/streams[id=feed]/temperature_k" (get-in conflict [:pages 1 :differences :items 0 :path])))
        (is (= 300 (get-in conflict [:pages 1 :differences :items 0 :after])))
        (is (empty? (get-in candidate [:pages 1 :differences :items])))
        (is (= ["single" "single"] (mapv :state separate)))
        (is (= 2 (:candidate_count pid-page)))
        (is (= 1 (:decided_count pid-page)))
        (is (= 200 (:status response)))
        (is (= "no-store" (get-in response [:headers "Cache-Control"])))
        (is (= "candidate" (get-in report ["groups" 0 "state"])))
        (let [invalid (assoc-in reordered ["case" "schema_version"] "99.0.0")
              result (with-redefs [store/get-version (fn [& _] {:snapshot invalid :version 1 :head_version 1})]
                       (handler {:request-method :get :uri "/api/drawings/migration-test/versions/1/model-migration-preview"}))]
          (is (= 422 (:status result))))
        (is (= reordered (:snapshot (store/get-version db "drawing" "migration-test" 1))))
        (is (= 1 (count (store/list-versions db "drawing" "migration-test"))))))))

(deftest migration-preview-distinguishes-null-and-truncates
  (let [missing (update-in (snapshot) ["drawing_book" "sheets" 1 "snapshot" "case" "streams" 0] dissoc "temperature_k")
        item (get-in (evidence/migration-preview missing) [:groups 0 :pages 1 :differences :items 0])
        many (reduce (fn [book i] (assoc-in book ["drawing_book" "sheets" 1 "snapshot" "case" (str "extra-" i)] i))
                     (snapshot) (range 25))
        diff (get-in (evidence/migration-preview many) [:groups 0 :pages 1 :differences])]
    (is (= "/streams[id=feed]/temperature_k" (:path item)))
    (is (true? (:before_present item)))
    (is (nil? (:before item)))
    (is (false? (:after_present item)))
    (is (= 20 (count (:items diff))))
    (is (true? (:truncated diff)))))

(deftest explicit-shared-model-draft-round-trips
  (let [original (assoc-in (snapshot) ["drawing_book" "sheets" 1 "snapshot" "case" "drawing_rules"]
                           {"require_equipment_tags" true})
        shared (shared-model/build-draft original {"s1" "model-a" "s2" "model-a"})
        separate (shared-model/build-draft original {"s1" "model-a" "s2" "model-b"})
        conflicting (assoc-in original ["drawing_book" "sheets" 1 "snapshot" "case" "streams" 0 "temperature_k"] 300)
        reordered (update-in original ["drawing_book" "sheets" 1 "snapshot" "case" "units"] #(vec (reverse %)))
        unknown (assoc-in original ["case" "schema_version"] "99.0.0")]
    (is (= 1 (count (get shared "models"))))
    (is (= 2 (count (get separate "models"))))
    (is (= original (shared-model/restore-snapshot shared)))
    (is (= original (shared-model/restore-snapshot separate)))
    (is (= :invalid (code-of #(shared-model/build-draft original {"s1" "model-a"}))))
    (is (= :invalid (code-of #(shared-model/build-draft original {"s1" "model-a" "s2" "model-a" "other" "x"}))))
    (is (= :invalid (code-of #(shared-model/build-draft original {"s1" "" "s2" "model-a"}))))
    (is (= :invalid (code-of #(shared-model/build-draft conflicting {"s1" "model-a" "s2" "model-a"}))))
    (is (= :invalid (code-of #(shared-model/build-draft reordered {"s1" "model-a" "s2" "model-a"}))))
    (is (= :invalid (code-of #(shared-model/build-draft unknown {"s1" "model-a" "s2" "model-a"}))))
    (is (= :invalid (code-of #(shared-model/build-draft (base) {"legacy" "model-a"}))))
    (is (= :invalid (code-of #(shared-model/restore-snapshot (assoc shared "root_model_id" "unknown")))))))

(deftest shared-draft-preserves-page-evidence-and-rejects-malformed-references
  (let [source {"sha256" (apply str (repeat 64 "a")) "format" "contract-json" "size_bytes" 42}
        proposals (pid/proposals {:version 1 :snapshot (base)})
        original (-> (snapshot)
                     (assoc "input_source" source)
                     (assoc-in ["drawing_book" "sheets" 0 "snapshot" "input_source"] source)
                     (assoc-in ["drawing_book" "sheets" 1 "snapshot" "pid"] proposals))
        draft (shared-model/build-draft original {"s1" "model-a" "s2" "model-a"})]
    (is (= original (shared-model/restore-snapshot draft)))
    (is (= proposals (get-in draft ["pages" 1 "content" "pid"])))
    (is (= source (get-in draft ["pages" 0 "content" "input_source"])))
    (is (= :invalid (code-of #(shared-model/restore-snapshot (assoc draft "models" 42)))))
    (is (= :invalid (code-of #(shared-model/restore-snapshot (assoc draft "unknown" true)))))
    (is (= :invalid (code-of #(shared-model/restore-snapshot (assoc-in draft ["pages" 0 "case_local" "title"] "覆盖")))))
    (is (= :invalid (code-of #(shared-model/restore-snapshot (assoc-in draft ["pages" 1 "model_id"] "missing")))))
    (is (= :invalid (code-of #(shared-model/restore-snapshot (assoc-in draft ["models" "orphan"] (get-in draft ["models" "model-a"]))))))
    (is (= :invalid (code-of #(shared-model/restore-snapshot (assoc-in draft ["pages" 1 "sheet" "id"] "s1")))))))

(deftest migration-draft-api-is-read-only
  (with-database
    (fn [db]
      (let [original (snapshot)
            _ (store/create-asset! db "drawing" "draft-test" "测试" original "初始")
            handler (web/handler db)
            request (fn [body]
                      (handler {:request-method :post :uri "/api/drawings/draft-test/versions/1/model-migration-draft"
                                :headers {"content-type" "application/json"}
                                :body (java.io.ByteArrayInputStream. (.getBytes (json/write-str body) java.nio.charset.StandardCharsets/UTF_8))}))
            ok (request {"assignments" {"s1" "model-a" "s2" "model-a"}})
            report (json/read-str (:body ok))]
        (is (= 200 (:status ok)))
        (is (= "no-store" (get-in ok [:headers "Cache-Control"])))
        (is (true? (get report "roundtrip_verified")))
        (is (= ["s1" "s2"] (get-in report ["models" 0 "page_ids"])))
        (is (= 422 (:status (request {"assignments" {"s1" "model-a"}}))))
        (is (= 422 (:status (request {"assignments" {"s1" "model-a" "s2" "model-a"} "extra" true}))))
        (is (= original (:snapshot (store/get-version db "drawing" "draft-test" 1))))
        (is (= 1 (count (store/list-versions db "drawing" "draft-test"))))))))

(deftest saved-migration-plans-retain-source-and-expire
  (with-database
    (fn [db]
      (let [original (snapshot)
            assignments {"s1" "model-a" "s2" "model-a"}
            _ (store/create-asset! db "drawing" "plan-test" "测试" original "初始")
            handler (web/handler db)
            post (fn [version body]
                   (handler {:request-method :post :uri (str "/api/drawings/plan-test/versions/" version "/model-migration-plans")
                             :headers {"content-type" "application/json"}
                             :body (java.io.ByteArrayInputStream. (.getBytes (json/write-str body) java.nio.charset.StandardCharsets/UTF_8))}))
            created (post 1 {"assignments" assignments})
            plan (json/read-str (:body created))
            get-plans (fn [h] (h {:request-method :get :uri "/api/drawings/plan-test/model-migration-plans"}))
            reopened (store/open-database! (:path db))]
        (is (= 201 (:status created)))
        (is (= assignments (get plan "assignments")))
        (is (= "prepared" (get plan "status")))
        (is (= 1 (count (store/list-versions db "drawing" "plan-test"))))
        (is (= false (get-in (json/read-str (:body (get-plans (web/handler reopened)))) ["items" 0 "stale"])))
        (is (= 422 (:status (post 1 {"assignments" {"s1" "model-a"}}))))
        (is (= 1 (count (store/list-model-migration-plans db "plan-test"))))
        (store/save-version! db "drawing" "plan-test" 1 original "新版本")
        (is (= 409 (:status (post 1 {"assignments" assignments}))))
        (is (= true (get-in (json/read-str (:body (get-plans handler))) ["items" 0 "stale"])))
        (is (= 1 (count (store/list-model-migration-plans db "plan-test"))))
        (is (= original (:snapshot (store/get-version db "drawing" "plan-test" 1))))))))

(deftest concurrent-plan-and-version-save
  (with-database
    (fn [db]
      (let [other (store/open-database! (:path db))]
        (doseq [index (range 5)]
          (let [id (str "plan-race-" index) original (snapshot) start (promise)
                _ (store/create-asset! db "drawing" id "并发测试" original "初始")
                plan (future @start
                             (try (:status (store/create-model-migration-plan! other id 1 {"s1" "a" "s2" "a"}))
                                  (catch clojure.lang.ExceptionInfo e (:error/code (ex-data e)))))
                save (future @start (store/save-version! db "drawing" id 1 original "并发保存"))]
            (deliver start true)
            (is (= 2 (:version @save)))
            (is (contains? #{"prepared" :conflict} @plan))
            (let [plans (store/list-model-migration-plans db id)]
              (is (= (if (= "prepared" @plan) 1 0) (count plans)))
              (is (every? :stale plans)))))))))

(deftest shared-model-update-invalidates-decisions-across-pages
  (let [pid-data (-> (pid/proposals {:version 1 :snapshot (base)})
                     (assoc-in ["items" 0 "status"] "confirmed")
                     (assoc-in ["items" 0 "reviewer"] "测试人员")
                     (assoc-in ["items" 1 "status"] "rejected")
                     (assoc-in ["items" 1 "reviewer"] "测试人员"))
        original (assoc-in (snapshot) ["drawing_book" "sheets" 1 "snapshot" "pid"] pid-data)
        draft (shared-model/build-draft original {"s1" "model-a" "s2" "model-a"})
        model (get-in draft ["models" "model-a"])
        changed (assoc-in model ["units" 0 "name"] "测试名称")
        result (shared-model/update-model-draft draft "model-a" changed)
        restored (shared-model/restore-snapshot (:draft result))
        separate (shared-model/build-draft original {"s1" "model-a" "s2" "model-b"})
        separate-result (shared-model/update-model-draft separate "model-a" changed)
        separate-book (shared-model/restore-snapshot (:draft separate-result))
        active-book (assoc-in original ["drawing_book" "active_id"] "s2")
        active-original (assoc (get-in active-book ["drawing_book" "sheets" 1 "snapshot"])
                               "drawing_book" (get active-book "drawing_book"))
        active-draft (shared-model/build-draft active-original {"s1" "model-a" "s2" "model-a"})
        active-result (shared-model/restore-snapshot (:draft (shared-model/update-model-draft active-draft "model-a" changed)))]
    (is (= ["s1" "s2"] (mapv :sheet_id (:affected_pages result))))
    (is (= [0 2] (mapv :decisions_needing_review (:affected_pages result))))
    (is (= "测试名称" (get-in restored ["case" "units" 0 "name"])))
    (is (= "测试名称" (get-in restored ["drawing_book" "sheets" 1 "snapshot" "case" "units" 0 "name"])))
    (is (= ["needs-review" "needs-review"] (mapv #(get % "status") (take 2 (get-in restored ["drawing_book" "sheets" 1 "snapshot" "pid" "items"])))))
    (is (nil? (get-in restored ["drawing_book" "sheets" 1 "snapshot" "pid" "items" 0 "reviewer"])))
    (is (= "confirmed" (get-in original ["drawing_book" "sheets" 1 "snapshot" "pid" "items" 0 "status"])))
    (is (= pid-data (get-in separate-book ["drawing_book" "sheets" 1 "snapshot" "pid"])))
    (is (= "needs-review" (get-in active-result ["pid" "items" 0 "status"])))
    (is (= [] (:affected_pages (shared-model/update-model-draft draft "model-a" model))))
    (is (= :invalid (code-of #(shared-model/update-model-draft draft "unknown" model))))
    (is (= :invalid (code-of #(shared-model/update-model-draft draft "model-a" (assoc model "drawing_rules" {})))))
    (is (= :invalid (code-of #(shared-model/update-model-draft draft "model-a" (assoc-in model ["units" 0 "type"] "pump")))))
    (is (= :invalid (code-of #(shared-model/update-model-draft draft "model-a" (assoc-in model ["streams" 0 "to"] nil)))))))

(deftest reconnect-preview-resets-only-affected-page-routes
  (let [content (-> (base)
                    (assoc "pid_routes" {"stream:distillate" [{"x" 70 "y" 80}] "stream:cooled" [{"x" 90 "y" 100}]})
                    (assoc-in ["case" "provenance" "origin"] "manual")
                    (assoc "routes" {"stream:distillate" [{"x" 10 "y" 20}]
                                     "stream:cooled" [{"x" 30 "y" 40}]}))
        pid-data (-> (pid/proposals {:version 1 :snapshot content})
                     (assoc-in ["items" 0 "stream_id"] "distillate")
                     (assoc-in ["items" 0 "position"] {"x" 20 "y" 30})
                     (assoc-in ["items" 0 "status"] "confirmed")
                     (assoc-in ["items" 0 "reviewer"] "测试人员"))
        content2 (assoc content "pid" pid-data)
        initial (assoc content "drawing_book" {"schema_version" "1.0.0" "active_id" "s1"
                                               "project" {"company" "" "project_name" "" "project_number" "" "client" "" "discipline" ""}
                                               "sheets" [(sheet "s1" "pfd" content) (sheet "s2" "pid" content2)]})
        draft (shared-model/build-draft initial {"s1" "a" "s2" "a"})
        model (get-in draft ["models" "a"])
        next-model (disconnect-distillate model)
        result (shared-model/reconnect-model-draft draft "a" next-model)
        restored (shared-model/restore-snapshot (:draft result))
        independent (shared-model/build-draft initial {"s1" "a" "s2" "b"})
        independent-result (shared-model/restore-snapshot (:draft (shared-model/reconnect-model-draft independent "a" next-model)))]
    (is (= "distillate" (:stream_id result)))
    (is (= [true true] (mapv :route_will_reset (:affected_pages result))))
    (is (= [0 1] (mapv :decisions_needing_review (:affected_pages result))))
    (is (= [0 1] (mapv :positioned_candidates (:affected_pages result))))
    (is (nil? (get-in restored ["routes" "stream:distillate"])))
    (is (nil? (get-in restored ["pid_routes" "stream:distillate"])))
    (is (= [{"x" 90 "y" 100}] (get-in restored ["pid_routes" "stream:cooled"])))
    (is (nil? (get-in restored ["drawing_book" "sheets" 1 "snapshot" "pid_routes" "stream:distillate"])))
    (is (= [{"x" 30 "y" 40}] (get-in restored ["routes" "stream:cooled"])))
    (is (nil? (get-in restored ["drawing_book" "sheets" 1 "snapshot" "routes" "stream:distillate"])))
    (is (= "needs-review" (get-in restored ["drawing_book" "sheets" 1 "snapshot" "pid" "items" 0 "status"])))
    (is (= content2 (get-in independent-result ["drawing_book" "sheets" 1 "snapshot"])))
    (is (= "confirmed" (get-in initial ["drawing_book" "sheets" 1 "snapshot" "pid" "items" 0 "status"])))
    (let [back (assoc-in next-model ["streams" 1 "to"] (get-in model ["streams" 1 "to"]))
          again (shared-model/reconnect-model-draft (:draft result) "a" back)]
      (is (= (get-in next-model ["streams" 1 "field_provenance" "to" "original_json"])
             (get-in again [:draft "models" "a" "streams" 1 "field_provenance" "to" "original_json"])))
      (is (= :invalid (code-of #(shared-model/reconnect-model-draft (:draft result) "a"
                                                                    (assoc-in back ["streams" 1 "field_provenance" "to" "original_json"] "null"))))))
    (is (= :invalid (code-of #(shared-model/reconnect-model-draft draft "a" model))))
    (is (= :invalid (code-of #(shared-model/reconnect-model-draft draft "a" (assoc-in next-model ["streams" 1 "field_provenance" "to" "original_json"] "null")))))
    (is (= :invalid (code-of #(shared-model/reconnect-model-draft draft "a" (assoc-in next-model ["streams" 1 "mass_flow_kg_h"] 77)))))
    (is (= :invalid (code-of #(shared-model/reconnect-model-draft draft "a" (update-in next-model ["streams" 1] dissoc "field_provenance")))))
    (is (= :invalid (code-of #(shared-model/reconnect-model-draft draft "a" (assoc-in next-model ["units" 0 "type"] "pump")))))
    (is (= :invalid (code-of #(shared-model/reconnect-model-draft draft "a" (assoc-in next-model ["streams" 2 "from"] nil)))))
    (is (= :invalid (code-of #(shared-model/reconnect-model-draft draft "a" (assoc-in model ["streams" 1 "to"] {"unit_id" "missing" "port_id" "in"})))))))
(defn- test-new-unit []
  {"id" "unit-new" "name" "测试泵" "type" "pump"
   "ports" [{"id" "in" "direction" "in" "side" "left"
             "field_provenance" {"side" {"origin" "manual" "source_reference" "测试"}}}]
   "field_provenance" {"name" {"origin" "manual" "source_reference" "测试"}
                       "type" {"origin" "manual" "source_reference" "测试"}}})

(deftest shared-unit-addition-preserves-explicit-data
  (let [pid-data (-> (pid/proposals {:version 1 :snapshot (base)})
                     (assoc-in ["items" 0 "status"] "confirmed")
                     (assoc-in ["items" 0 "reviewer"] "测试人员"))
        original (assoc-in (snapshot) ["drawing_book" "sheets" 1 "snapshot" "pid"] pid-data)
        shared (shared-model/build-draft original {"s1" "a" "s2" "a"})
        separate (shared-model/build-draft original {"s1" "a" "s2" "b"})
        old (get-in shared ["models" "a"])
        next (-> old (assoc "schema_version" "0.2.0") (update "units" conj (test-new-unit)))
        result (shared-model/add-unit-model-draft shared "a" next)
        restored (shared-model/restore-snapshot (:draft result))
        separate-result (shared-model/restore-snapshot (:draft (shared-model/add-unit-model-draft separate "a" next)))]
    (is (= "unit-new" (:unit_id result)))
    (is (= [0 1] (mapv :decisions_needing_review (:affected_pages result))))
    (is (= (test-new-unit) (last (get-in restored ["case" "units"]))))
    (is (= (test-new-unit) (last (get-in restored ["drawing_book" "sheets" 1 "snapshot" "case" "units"]))))
    (is (= (get-in original ["case" "streams"]) (get-in restored ["case" "streams"])))
    (is (= "needs-review" (get-in restored ["drawing_book" "sheets" 1 "snapshot" "pid" "items" 0 "status"])))
    (is (= (get-in original ["drawing_book" "sheets" 1]) (get-in separate-result ["drawing_book" "sheets" 1])))
    (is (= :invalid (code-of #(shared-model/add-unit-model-draft shared "a" old))))
    (is (= :invalid (code-of #(shared-model/add-unit-model-draft shared "a" (assoc-in next ["units" 0 "name"] "额外改动")))))
    (is (= :invalid (code-of #(shared-model/add-unit-model-draft shared "a" (assoc-in next ["units" 3 "ports"] [])))))
    (is (= :invalid (code-of #(shared-model/add-unit-model-draft shared "a" (assoc-in next ["units" 3 "ports" 0 "field_provenance" "side" "origin"] "unknown")))))
    (is (= :invalid (code-of #(shared-model/add-unit-model-draft shared "a" (assoc-in next ["units" 3 "id"] "COLUMN-01")))))))
(deftest shared-unit-removal-preserves-history-and-other-models
  (let [content (-> (base) (assoc-in ["case" "schema_version"] "0.2.0")
                    (update-in ["case" "units"] conj (test-new-unit))
                    (assoc "positions" {"unit:unit-new" {"x" 200 "y" 100} "unit:column-01" {"x" 10 "y" 20}}))
        pid-data (-> (pid/proposals {:version 1 :snapshot content})
                     (assoc-in ["items" 0 "status"] "confirmed")
                     (assoc-in ["items" 0 "reviewer"] "测试人员"))
        content2 (assoc content "pid" pid-data)
        original (assoc content "drawing_book" {"schema_version" "1.0.0" "active_id" "s1"
                                                 "project" {"company" "" "project_name" "" "project_number" "" "client" "" "discipline" ""}
                                                 "sheets" [(sheet "s1" "pfd" content) (sheet "s2" "pid" content2)]})
        shared (shared-model/build-draft original {"s1" "a" "s2" "a"})
        separate (shared-model/build-draft original {"s1" "a" "s2" "b"})
        model (get-in shared ["models" "a"])
        next (update model "units" pop)
        result (shared-model/remove-unit-model-draft shared "a" next)
        restored (shared-model/restore-snapshot (:draft result))
        separate-result (shared-model/restore-snapshot (:draft (shared-model/remove-unit-model-draft separate "a" next)))]
    (is (= "unit-new" (:unit_id result)))
    (is (= [true true] (mapv :position_will_remove (:affected_pages result))))
    (is (= [0 1] (mapv :decisions_needing_review (:affected_pages result))))
    (is (nil? (get-in restored ["positions" "unit:unit-new"])))
    (is (= {"x" 10 "y" 20} (get-in restored ["positions" "unit:column-01"])))
    (is (= 3 (count (get-in restored ["drawing_book" "sheets" 1 "snapshot" "case" "units"]))))
    (is (= "needs-review" (get-in restored ["drawing_book" "sheets" 1 "snapshot" "pid" "items" 0 "status"])))
    (is (= (get-in original ["drawing_book" "sheets" 1]) (get-in separate-result ["drawing_book" "sheets" 1])))
    (is (= :invalid (code-of #(shared-model/remove-unit-model-draft shared "a" model))))
    (is (= :invalid (code-of #(shared-model/remove-unit-model-draft shared "a" (assoc-in next ["streams" 0 "name"] "额外修改")))))
    (let [remove-connected (update model "units" #(filterv (fn [u] (not= "column-01" (get u "id"))) %))]
      (is (= :invalid (code-of #(shared-model/remove-unit-model-draft shared "a" remove-connected)))))))
(defn- test-new-port []
  {"id" "spare" "direction" "in" "side" "left"
   "field_provenance" {"side" {"origin" "manual" "source_reference" "测试"}}})

(deftest shared-port-change-preserves-explicit-topology
  (let [pid-data (-> (pid/proposals {:version 1 :snapshot (base)})
                     (assoc-in ["items" 0 "status"] "confirmed")
                     (assoc-in ["items" 0 "reviewer"] "测试人员"))
        original (assoc-in (snapshot) ["drawing_book" "sheets" 1 "snapshot" "pid"] pid-data)
        shared (shared-model/build-draft original {"s1" "a" "s2" "a"})
        separate (shared-model/build-draft original {"s1" "a" "s2" "b"})
        model (get-in shared ["models" "a"])
        added (-> model (assoc "schema_version" "0.2.0") (update-in ["units" 0 "ports"] conj (test-new-port)))
        result (shared-model/change-port-model-draft shared "a" added "add")
        restored (shared-model/restore-snapshot (:draft result))
        separate-result (shared-model/restore-snapshot (:draft (shared-model/change-port-model-draft separate "a" added "add")))
        removed (update-in added ["units" 0 "ports"] pop)
        remove-result (shared-model/change-port-model-draft (:draft result) "a" removed "remove")]
    (is (= ["column-01" "spare" "add"] ((juxt :unit_id :port_id :operation) result)))
    (is (= [0 1] (mapv :decisions_needing_review (:affected_pages result))))
    (is (= (test-new-port) (last (get-in restored ["drawing_book" "sheets" 1 "snapshot" "case" "units" 0 "ports"]))))
    (is (= (get-in original ["case" "streams"]) (get-in restored ["case" "streams"])))
    (is (= "needs-review" (get-in restored ["drawing_book" "sheets" 1 "snapshot" "pid" "items" 0 "status"])))
    (is (= (get-in original ["drawing_book" "sheets" 1]) (get-in separate-result ["drawing_book" "sheets" 1])))
    (is (= ["column-01" "spare" "remove"] ((juxt :unit_id :port_id :operation) remove-result)))
    (is (= :invalid (code-of #(shared-model/change-port-model-draft shared "a" model "add"))))
    (is (= :invalid (code-of #(shared-model/change-port-model-draft shared "a" (assoc-in added ["units" 0 "ports" 3 "field_provenance" "side" "origin"] "unknown") "add"))))
    (is (= :invalid (code-of #(shared-model/change-port-model-draft shared "a" (assoc-in added ["streams" 0 "name"] "额外修改") "add"))))
    (is (= :invalid (code-of #(shared-model/change-port-model-draft shared "a" (update-in model ["units" 0 "ports"] pop) "remove"))))))
(defn- test-new-stream []
  {"id" "stream-new" "name" "测试物流" "from" nil "to" {"unit_id" "unit-new" "port_id" "in"}
   "temperature_k" nil "pressure_pa_abs" nil "mass_flow_kg_h" nil "mass_fractions" nil
   "field_provenance" {"name" {"origin" "manual"} "from" {"origin" "manual"} "to" {"origin" "manual"}}})

(deftest shared-stream-change-preserves-explicit-topology
  (let [content (-> (base) (assoc-in ["case" "schema_version"] "0.2.0") (update-in ["case" "units"] conj (test-new-unit)))
        pid-data (-> (pid/proposals {:version 1 :snapshot content})
                     (assoc-in ["items" 0 "status"] "confirmed")
                     (assoc-in ["items" 0 "reviewer"] "测试人员"))
        original (assoc content "drawing_book" {"schema_version" "1.0.0" "active_id" "s1"
                                                 "project" {"company" "" "project_name" "" "project_number" "" "client" "" "discipline" ""}
                                                 "sheets" [(sheet "s1" "pfd" content) (sheet "s2" "pid" (assoc content "pid" pid-data))]})
        shared (shared-model/build-draft original {"s1" "a" "s2" "a"})
        separate (shared-model/build-draft original {"s1" "a" "s2" "b"})
        model (get-in shared ["models" "a"])
        added (update model "streams" conj (test-new-stream))
        result (shared-model/change-stream-model-draft shared "a" added "add")
        restored (shared-model/restore-snapshot (:draft result))
        separate-result (shared-model/restore-snapshot (:draft (shared-model/change-stream-model-draft separate "a" added "add")))
        routed (-> (:draft result)
                   (assoc-in ["root" "routes" "stream:stream-new"] [{"x" 1 "y" 2}])
                   (assoc-in ["pages" 0 "content" "routes" "stream:stream-new"] [{"x" 1 "y" 2}])
                   (assoc-in ["pages" 1 "content" "routes" "stream:stream-new"] [{"x" 3 "y" 4}])
                   (assoc-in ["root" "positions" "boundary:in:stream-new"] {"x" 5 "y" 6})
                   (assoc-in ["pages" 0 "content" "positions" "boundary:in:stream-new"] {"x" 5 "y" 6})
                   (assoc-in ["root" "label_offsets" "stream:stream-new"] {"distance" 0.7 "offset" 10})
                   (assoc-in ["pages" 0 "content" "label_offsets" "stream:stream-new"] {"distance" 0.7 "offset" 10}))
        removed (shared-model/change-stream-model-draft routed "a" model "remove")
        after (shared-model/restore-snapshot (:draft removed))]
    (is (= ["stream-new" "add"] ((juxt :stream_id :operation) result)))
    (is (= [0 1] (mapv :decisions_needing_review (:affected_pages result))))
    (is (= (test-new-stream) (last (get-in restored ["drawing_book" "sheets" 1 "snapshot" "case" "streams"]))))
    (is (= (get-in original ["drawing_book" "sheets" 1]) (get-in separate-result ["drawing_book" "sheets" 1])))
    (is (= [true true] (mapv :route_will_remove (:affected_pages removed))))
    (is (= [1 0] (mapv :boundary_positions_will_remove (:affected_pages removed))))
    (is (= [true false] (mapv :label_offset_will_remove (:affected_pages removed))))
    (is (nil? (get-in after ["routes" "stream:stream-new"])))
    (is (nil? (get-in after ["positions" "boundary:in:stream-new"])))
    (is (nil? (get-in after ["label_offsets" "stream:stream-new"])))
    (is (= :invalid (code-of #(shared-model/change-stream-model-draft shared "a" model "add"))))
    (is (= :invalid (code-of #(shared-model/change-stream-model-draft shared "a" (assoc-in added ["streams" 5 "to"] nil) "add"))))
    (is (= :invalid (code-of #(shared-model/change-stream-model-draft shared "a" (assoc-in added ["streams" 5 "mass_flow_kg_h"] 20) "add"))))
    (is (= :invalid (code-of #(shared-model/change-stream-model-draft shared "a" (assoc-in added ["streams" 5 "to" "port_id"] "missing") "add"))))
    (let [candidate (assoc-in routed ["pages" 1 "content" "pid" "items" 0 "stream_id"] "stream-new")]
      (is (= :invalid (code-of #(shared-model/change-stream-model-draft candidate "a" model "remove"))))
      (is (re-find #"s2.*1 项" (try (shared-model/change-stream-model-draft candidate "a" model "remove") ""
                                     (catch clojure.lang.ExceptionInfo e (.getMessage e))))))))
(deftest shared-port-geometry-preserves-provenance-and-resets-routes
  (let [content (assoc (base) "routes" {"stream:feed" [{"x" 1 "y" 2}] "stream:cooled" [{"x" 3 "y" 4}]})
        pid-data (-> (pid/proposals {:version 1 :snapshot content})
                     (assoc-in ["items" 0 "status"] "confirmed")
                     (assoc-in ["items" 0 "reviewer"] "测试人员"))
        original (assoc content "drawing_book" {"schema_version" "1.0.0" "active_id" "s1"
                                                "project" {"company" "" "project_name" "" "project_number" "" "client" "" "discipline" ""}
                                                "sheets" [(sheet "s1" "pfd" content) (sheet "s2" "pid" (assoc content "pid" pid-data))]})
        draft (shared-model/build-draft original {"s1" "a" "s2" "a"})
        separate (shared-model/build-draft original {"s1" "a" "s2" "b"})
        model (get-in draft ["models" "a"])
        next (-> model (assoc "schema_version" "0.2.0") (assoc-in ["units" 0 "ports" 0 "side"] "top")
                 (assoc-in ["units" 0 "ports" 0 "field_provenance" "side"] {"origin" "manual" "original_json" "null" "original_origin" "unknown"}))
        result (shared-model/change-port-geometry-model-draft draft "a" next)
        restored (shared-model/restore-snapshot (:draft result))
        separate-result (shared-model/restore-snapshot (:draft (shared-model/change-port-geometry-model-draft separate "a" next)))]
    (is (= ["column-01" "feed"] ((juxt :unit_id :port_id) result)))
    (is (= [["stream:feed"] ["stream:feed"]] (mapv :routes_will_reset (:affected_pages result))))
    (is (= [0 1] (mapv :decisions_needing_review (:affected_pages result))))
    (is (nil? (get-in restored ["routes" "stream:feed"])))
    (is (= [{"x" 3 "y" 4}] (get-in restored ["routes" "stream:cooled"])))
    (is (= "needs-review" (get-in restored ["drawing_book" "sheets" 1 "snapshot" "pid" "items" 0 "status"])))
    (is (= (get-in original ["drawing_book" "sheets" 1]) (get-in separate-result ["drawing_book" "sheets" 1])))
    (is (= :invalid (code-of #(shared-model/change-port-geometry-model-draft draft "a" model))))
    (is (= :invalid (code-of #(shared-model/change-port-geometry-model-draft draft "a" (assoc-in next ["units" 0 "ports" 0 "field_provenance" "side" "original_json"] "\"fake\"")))))
    (is (= :invalid (code-of #(shared-model/change-port-geometry-model-draft draft "a" (assoc-in next ["streams" 0 "name"] "额外修改")))))
    (let [bad-binding (-> next (assoc-in ["units" 0 "ports" 0 "symbol_binding"] {"symbol_id" "t" "port_id" "missing"})
                          (assoc-in ["units" 0 "ports" 0 "field_provenance" "symbol_binding"] {"origin" "manual" "original_json" "null" "original_origin" "unknown"}))]
      (is (= :invalid (code-of #(shared-model/change-port-geometry-model-draft draft "a" bad-binding)))))))
(deftest shared-port-geometry-requires-matching-page-anchors
  (let [content (assoc-in (base) ["symbols" 0 "catalog" "port_definitions"]
                          [{"id" "anchor" "direction" "in" "side" "top" "offset" 0.4}])
        book (fn [second-content] (assoc content "drawing_book" {"schema_version" "1.0.0" "active_id" "s1"
                                                                   "project" {"company" "" "project_name" "" "project_number" "" "client" "" "discipline" ""}
                                                                   "sheets" [(sheet "s1" "pfd" content) (sheet "s2" "pid" second-content)]}))
        draft (shared-model/build-draft (book content) {"s1" "a" "s2" "a"})
        mismatched (assoc-in content ["symbols" 0 "catalog" "port_definitions" 0 "side"] "left")
        bad-draft (shared-model/build-draft (book mismatched) {"s1" "a" "s2" "a"})
        model (get-in draft ["models" "a"])
        provenance {"origin" "manual" "original_json" "null" "original_origin" "unknown"}
        next (-> model (assoc "schema_version" "0.2.0")
                 (assoc-in ["units" 0 "ports" 0 "side"] "top")
                 (assoc-in ["units" 0 "ports" 0 "offset"] 0.4)
                 (assoc-in ["units" 0 "ports" 0 "symbol_binding"] {"symbol_id" "t" "port_id" "anchor"})
                 (assoc-in ["units" 0 "ports" 0 "field_provenance"] {"side" provenance "offset" provenance "symbol_binding" provenance}))]
    (is (= "feed" (:port_id (shared-model/change-port-geometry-model-draft draft "a" next))))
    (is (= :invalid (code-of #(shared-model/change-port-geometry-model-draft bad-draft "a" next))))
    (is (re-find #"s2" (try (shared-model/change-port-geometry-model-draft bad-draft "a" next) ""
                             (catch clojure.lang.ExceptionInfo e (.getMessage e)))))))
(deftest shared-unit-type-change-preserves-origin-and-resets-routes
  (let [binding {"symbol_id" "t" "port_id" "anchor"}
        content (-> (base) (assoc-in ["case" "units" 0 "ports" 0 "side"] "top")
                    (assoc-in ["case" "units" 0 "ports" 0 "offset"] 0.4)
                    (assoc-in ["case" "units" 0 "ports" 0 "symbol_binding"] binding)
                    (assoc-in ["symbols" 0 "catalog" "port_definitions"] [{"id" "anchor" "direction" "in" "side" "top" "offset" 0.4}])
                    (assoc "routes" {"stream:feed" [{"x" 1 "y" 2}] "stream:distillate" [{"x" 3 "y" 4}] "stream:cooled" [{"x" 5 "y" 6}]}))
        pid-data (-> (pid/proposals {:version 1 :snapshot content})
                     (assoc-in ["items" 0 "status"] "confirmed")
                     (assoc-in ["items" 0 "reviewer"] "测试人员"))
        original (assoc content "drawing_book" {"schema_version" "1.0.0" "active_id" "s1"
                                                 "project" {"company" "" "project_name" "" "project_number" "" "client" "" "discipline" ""}
                                                 "sheets" [(sheet "s1" "pfd" content) (sheet "s2" "pid" (assoc content "pid" pid-data))]})
        draft (shared-model/build-draft original {"s1" "a" "s2" "a"})
        separate (shared-model/build-draft original {"s1" "a" "s2" "b"})
        model (get-in draft ["models" "a"])
        next (-> model (assoc "schema_version" "0.2.0") (assoc-in ["units" 0 "type"] "pump")
                 (assoc-in ["units" 0 "field_provenance" "type"] {"origin" "manual" "original_json" "\"distillation-column\"" "original_origin" "unknown"})
                 (update-in ["units" 0 "ports" 0] dissoc "symbol_binding")
                 (assoc-in ["units" 0 "ports" 0 "field_provenance" "symbol_binding"] {"origin" "manual" "original_json" (json/write-str binding) "original_origin" "unknown"}))
        result (shared-model/change-unit-type-model-draft draft "a" next)
        restored (shared-model/restore-snapshot (:draft result))
        separate-result (shared-model/restore-snapshot (:draft (shared-model/change-unit-type-model-draft separate "a" next)))]
    (is (= "column-01" (:unit_id result)))
    (is (= [["stream:feed" "stream:distillate"] ["stream:feed" "stream:distillate"]] (mapv :routes_will_reset (:affected_pages result))))
    (is (= [0 1] (mapv :decisions_needing_review (:affected_pages result))))
    (is (nil? (get-in restored ["routes" "stream:feed"])))
    (is (= [{"x" 5 "y" 6}] (get-in restored ["routes" "stream:cooled"])))
    (is (nil? (get-in restored ["case" "units" 0 "ports" 0 "symbol_binding"])))
    (is (= binding (json/read-str (get-in restored ["case" "units" 0 "ports" 0 "field_provenance" "symbol_binding" "original_json"]))))
    (is (= "needs-review" (get-in restored ["drawing_book" "sheets" 1 "snapshot" "pid" "items" 0 "status"])))
    (is (= (get-in original ["drawing_book" "sheets" 1]) (get-in separate-result ["drawing_book" "sheets" 1])))
    (is (= :invalid (code-of #(shared-model/change-unit-type-model-draft draft "a" model))))
    (is (= :invalid (code-of #(shared-model/change-unit-type-model-draft draft "a" (assoc-in next ["units" 0 "field_provenance" "type" "original_json"] "\"fake\"")))))
    (is (= :invalid (code-of #(shared-model/change-unit-type-model-draft draft "a" (assoc-in next ["streams" 0 "name"] "额外修改")))))
    (is (= :invalid (code-of #(shared-model/change-unit-type-model-draft draft "a" (assoc-in next ["units" 0 "ports" 0 "symbol_binding"] binding)))))))
(deftest shared-version-commit-update-restore-and-rollback
  (with-database
    (fn [db]
      (let [pid-data (-> (pid/proposals {:version 1 :snapshot (base)})
                         (assoc-in ["items" 0 "status"] "confirmed")
                         (assoc-in ["items" 0 "reviewer"] "测试人员"))
            original (assoc-in (snapshot) ["drawing_book" "sheets" 1 "snapshot" "pid"] pid-data)
            _ (store/create-asset! db "drawing" "shared-test" "测试" original "初始")
            plan (store/create-model-migration-plan! db "shared-test" 1 {"s1" "model-a" "s2" "model-a"})]
        (is (= :not-found (code-of #(store/commit-model-migration! db "shared-test" 1 "missing"))))
        (is (= 1 (count (store/list-versions db "drawing" "shared-test"))))
        (let [committed (store/commit-model-migration! db "shared-test" 1 (:id plan))
              reopened (store/open-database! (:path db))
              shared (store/get-shared-model-revision reopened "shared-test" 2)
              model (get-in shared [:draft "models" "model-a"])
              changed (assoc-in model ["units" 0 "name"] "共享测试名称")
              one-page (-> original (assoc-in ["case" "units" 0 "name"] "单页修改")
                           (assoc-in ["drawing_book" "sheets" 0 "snapshot" "case" "units" 0 "name"] "单页修改"))
              structural (-> original (assoc-in ["case" "units" 0 "type"] "pump")
                             (assoc-in ["drawing_book" "sheets" 0 "snapshot" "case" "units" 0 "type"] "pump")
                             (assoc-in ["drawing_book" "sheets" 1 "snapshot" "case" "units" 0 "type"] "pump"))]
          (is (= 2 (:version committed)))
          (is (= "migrated" (:status (first (store/list-model-migration-plans db "shared-test")))))
          (is (= original (:snapshot committed)))
          (is (= (:id plan) (:source_plan_id shared)))
          (is (= :conflict (code-of #(store/commit-model-migration! db "shared-test" 1 (:id plan)))))
          (is (= :invalid (code-of #(store/save-version! db "drawing" "shared-test" 2 one-page "单页"))))
          (is (= :invalid (code-of #(store/save-version! db "drawing" "shared-test" 2 structural "结构"))))
          (is (= 2 (count (store/list-versions db "drawing" "shared-test"))))
          (let [updated (store/update-shared-model! db "shared-test" 2 "model-a" changed)
                new-snapshot (get-in updated [:drawing :snapshot])]
            (is (= 3 (get-in updated [:drawing :version])))
            (is (= [0 1] (mapv :decisions_needing_review (:affected_pages updated))))
            (is (= "共享测试名称" (get-in new-snapshot ["case" "units" 0 "name"])))
            (is (= "共享测试名称" (get-in new-snapshot ["drawing_book" "sheets" 1 "snapshot" "case" "units" 0 "name"])))
            (is (= "needs-review" (get-in new-snapshot ["drawing_book" "sheets" 1 "snapshot" "pid" "items" 0 "status"])))
            (is (= "confirmed" (get-in (store/get-version db "drawing" "shared-test" 2) [:snapshot "drawing_book" "sheets" 1 "snapshot" "pid" "items" 0 "status"])))
            (is (= new-snapshot (shared-model/restore-snapshot (:draft (store/get-shared-model-revision db "shared-test" 3)))))
            (is (= :conflict (code-of #(store/update-shared-model! db "shared-test" 2 "model-a" changed))))
            (store/restore-version! db "drawing" "shared-test" 3 2 "恢复共享版")
            (is (= original (:snapshot (store/get-version db "drawing" "shared-test" 4))))
            (is (= original (shared-model/restore-snapshot (:draft (store/get-shared-model-revision db "shared-test" 4)))))
            (store/restore-version! db "drawing" "shared-test" 4 1 "恢复迁移前")
            (is (= :not-found (code-of #(store/get-shared-model-revision db "shared-test" 5))))))))))

(deftest shared-reconnection-is-atomic-and-preserves-history
  (with-database
    (fn [db]
      (let [content (-> (base) (assoc-in ["case" "provenance" "origin"] "manual")
                        (assoc "routes" {"stream:distillate" [{"x" 10 "y" 20}]}))
            original (assoc content "drawing_book" {"schema_version" "1.0.0" "active_id" "s1"
                                                    "project" {"company" "" "project_name" "" "project_number" "" "client" "" "discipline" ""}
                                                    "sheets" [(sheet "s1" "pfd" content) (sheet "s2" "pid" content)]})
            _ (store/create-asset! db "drawing" "reconnect" "测试" original "初始")
            plan (store/create-model-migration-plan! db "reconnect" 1 {"s1" "a" "s2" "a"})
            _ (store/commit-model-migration! db "reconnect" 1 (:id plan))
            model (get-in (store/get-shared-model-revision db "reconnect" 2) [:draft "models" "a"])
            changed (disconnect-distillate model)
            preview (store/prepare-shared-reconnection db "reconnect" 2 "a" changed nil "s2")]
        (is (= "distillate" (:stream_id preview)))
        (is (= 2 (count (store/list-versions db "drawing" "reconnect"))))
        (is (= :invalid (code-of #(store/reconnect-shared-model! db "reconnect" 2 "a" model nil "s1"))))
        (is (= :invalid (code-of (fn [] (with-redefs [repo/insert-shared-model-revision! (fn [& _] (throw (ex-info "模拟失败" {:error/code :invalid})))]
                                          (store/reconnect-shared-model! db "reconnect" 2 "a" changed nil "s1"))))))
        (is (= 2 (:version (store/get-version db "drawing" "reconnect" nil))))
        (let [saved (store/reconnect-shared-model! db "reconnect" 2 "a" changed nil "s2")
              snapshot (get-in saved [:drawing :snapshot])]
          (is (= 3 (get-in saved [:drawing :version])))
          (is (= "s2" (get-in snapshot ["drawing_book" "active_id"])))
          (is (nil? (get-in snapshot ["case" "streams" 1 "to"])))
          (is (nil? (get-in snapshot ["drawing_book" "sheets" 0 "snapshot" "routes" "stream:distillate"])))
          (is (= original (:snapshot (store/get-version db "drawing" "reconnect" 2))))
          (is (= snapshot (shared-model/restore-snapshot (:draft (store/get-shared-model-revision db "reconnect" 3)))))
          (is (= :conflict (code-of #(store/reconnect-shared-model! db "reconnect" 2 "a" changed nil "s1")))))))))
(deftest shared-reconnection-http-preview-and-confirm
  (with-database
    (fn [db]
      (let [content (assoc-in (base) ["case" "provenance" "origin"] "manual")
            original (assoc content "drawing_book" {"schema_version" "1.0.0" "active_id" "s1"
                                                    "project" {"company" "" "project_name" "" "project_number" "" "client" "" "discipline" ""}
                                                    "sheets" [(sheet "s1" "pfd" content) (sheet "s2" "pid" content)]})
            _ (store/create-asset! db "drawing" "http-reconnect" "测试" original "初始")
            plan (store/create-model-migration-plan! db "http-reconnect" 1 {"s1" "a" "s2" "a"})
            _ (store/commit-model-migration! db "http-reconnect" 1 (:id plan))
            model (get-in (store/get-shared-model-revision db "http-reconnect" 2) [:draft "models" "a"])
            changed (disconnect-distillate model)
            handler (web/handler db)
            post (fn [suffix body] (handler {:request-method :post :uri (str "/api/drawings/http-reconnect/versions/2/shared-models/a/" suffix)
                                             :headers {"content-type" "application/json"} :body (io/input-stream (.getBytes (json/write-str body) "UTF-8"))}))
            preview (post "reconnection-preview" {"model" changed "page_id" "s1"})
            body (json/read-str (:body preview))]
        (is (= 200 (:status preview)))
        (is (= "distillate" (get body "stream_id")))
        (is (= 2 (count (get body "affected_pages"))))
        (is (= 2 (:version (store/get-version db "drawing" "http-reconnect" nil))))
        (is (= 422 (:status (post "reconnections" {"model" (assoc-in changed ["units" 0 "type"] "pump")}))))
        (is (= 201 (:status (post "reconnections" {"model" changed "page_id" "s1"}))))
        (is (= 409 (:status (post "reconnections" {"model" changed "page_id" "s1"}))))))))
(deftest concurrent-reconnection-and-ordinary-save
  (with-database
    (fn [db]
      (let [other (store/open-database! (:path db))]
        (doseq [index (range 3)]
          (let [content (assoc-in (base) ["case" "provenance" "origin"] "manual")
                original (assoc content "drawing_book" {"schema_version" "1.0.0" "active_id" "s1"
                                                        "project" {"company" "" "project_name" "" "project_number" "" "client" "" "discipline" ""}
                                                        "sheets" [(sheet "s1" "pfd" content) (sheet "s2" "pid" content)]})
                id (str "reconnection-race-" index)
                _ (store/create-asset! db "drawing" id "并发测试" original "初始")
                plan (store/create-model-migration-plan! db id 1 {"s1" "a" "s2" "a"})
                _ (store/commit-model-migration! db id 1 (:id plan))
                model (get-in (store/get-shared-model-revision db id 2) [:draft "models" "a"])
                changed (disconnect-distillate model) start (promise)
                reconnect (future @start (try (get-in (store/reconnect-shared-model! other id 2 "a" changed nil "s1") [:drawing :version])
                                              (catch clojure.lang.ExceptionInfo e (:error/code (ex-data e)))))
                save (future @start (try (:version (store/save-version! db "drawing" id 2 original "并发"))
                                         (catch clojure.lang.ExceptionInfo e (:error/code (ex-data e)))))]
            (deliver start true)
            (is (= #{3 :conflict} #{@reconnect @save}))
            (is (= [3 2 1] (mapv :version (store/list-versions db "drawing" id))))
            (let [saved (:snapshot (store/get-version db "drawing" id 3))]
              (is (= saved (shared-model/restore-snapshot (:draft (store/get-shared-model-revision db id 3)))))
              (is (= (if (= 3 @reconnect) nil {"unit_id" "exchanger-01" "port_id" "in"})
                     (get-in saved ["case" "streams" 1 "to"]))))))))))
(deftest adding-shared-page-preserves-model-and-history
  (with-database
    (fn [db]
      (let [original (snapshot)
            pid-data (-> (pid/proposals {:version 1 :snapshot (base)})
                         (assoc-in ["items" 0 "status"] "confirmed")
                         (assoc-in ["items" 0 "reviewer"] "测试人员"))
            original (-> original (assoc-in ["drawing_book" "sheets" 1 "snapshot" "pid"] pid-data)
                         (assoc-in ["drawing_book" "sheets" 1 "snapshot" "annotations"]
                                   [{"id" "note-1" "kind" "polyline" "points" [{"x" 1 "y" 2} {"x" 5 "y" 6}]}]))
            _ (store/create-asset! db "drawing" "add-shared-page" "测试" original "初始")
            plan (store/create-model-migration-plan! db "add-shared-page" 1 {"s1" "a" "s2" "b"})
            _ (store/commit-model-migration! db "add-shared-page" 1 (:id plan))]
        (is (= :invalid (code-of #(store/add-shared-page! db "add-shared-page" 2 "missing" "s3" "pid"))))
        (is (= :invalid (code-of #(store/add-shared-page! db "add-shared-page" 2 "s2" "s1" "pid"))))
        (is (= :invalid (code-of #(store/add-shared-page! db "add-shared-page" 2 "s2" "S1" "pid"))))
        (is (= :invalid (code-of #(store/add-shared-page! db "add-shared-page" 2 "s2" "s3" "unknown"))))
        (is (= :invalid (code-of (fn [] (with-redefs [repo/insert-shared-model-revision! (fn [& _] (throw (ex-info "模拟失败" {:error/code :invalid})))]
                                          (store/add-shared-page! db "add-shared-page" 2 "s2" "s3" "pid"))))))
        (is (= 2 (:version (store/get-version db "drawing" "add-shared-page" nil))))
        (let [saved (store/add-shared-page! db "add-shared-page" 2 "s2" "s3" "pid")
              next (:snapshot saved) page (get-in next ["drawing_book" "sheets" 2])]
          (is (= 3 (:version saved)))
          (is (= "s3" (get-in next ["drawing_book" "active_id"])))
          (is (= {"s1" "a" "s2" "b" "s3" "b"} (get-in saved [:shared_model :page_models])))
          (is (= (get-in original ["drawing_book" "sheets"]) (subvec (get-in next ["drawing_book" "sheets"]) 0 2)))
          (is (= (pid-copy/candidates-for-new-sheet pid-data 2) (get-in page ["snapshot" "pid"])))
          (is (= [] (get-in page ["snapshot" "edit_journal"])))
          (is (= [] (get-in page ["snapshot" "annotations"])))
          (is (= (get-in original ["drawing_book" "sheets" 1 "snapshot" "case"]) (get-in page ["snapshot" "case"])))
          (is (= original (:snapshot (store/get-version db "drawing" "add-shared-page" 2))))
          (is (= :conflict (code-of #(store/add-shared-page! db "add-shared-page" 2 "s1" "s4" "pfd"))))
          (let [pfd (store/add-shared-page! db "add-shared-page" 3 "s2" "s4" "pfd")]
            (is (= [] (get-in pfd [:snapshot "drawing_book" "sheets" 3 "snapshot" "annotations"])))
            (is (nil? (get-in pfd [:snapshot "drawing_book" "sheets" 3 "snapshot" "pid"]))))
          (store/restore-version! db "drawing" "add-shared-page" 4 2 "恢复旧图册")
          (is (= :invalid (code-of #(store/add-shared-page! db "add-shared-page" 5 "s2" "s3" "pid"))))
          (is (= 5 (:version (store/get-version db "drawing" "add-shared-page" nil)))))))))
(deftest shared-page-http-requires-source-and-matches-version
  (with-database
    (fn [db]
      (let [original (snapshot)
            _ (store/create-asset! db "drawing" "http-add-page" "测试" original "初始")
            plan (store/create-model-migration-plan! db "http-add-page" 1 {"s1" "a" "s2" "b"})
            _ (store/commit-model-migration! db "http-add-page" 1 (:id plan))
            handler (web/handler db)
            post (fn [body] (handler {:request-method :post :uri "/api/drawings/http-add-page/versions/2/shared-pages"
                                      :headers {"content-type" "application/json"} :body (io/input-stream (.getBytes (json/write-str body) "UTF-8"))}))]
        (is (= 422 (:status (post {"page_id" "s3" "kind" "pid"}))))
        (is (= 422 (:status (post {"source_page_id" "s2" "page_id" "s3" "kind" "pid" "model_id" "a"}))))
        (let [result (post {"source_page_id" "s2" "page_id" "s3" "kind" "pid"})
              body (json/read-str (:body result))]
          (is (= 201 (:status result)))
          (is (= "b" (get-in body ["shared_model" "page_models" "s3"])))
          (is (= 409 (:status (post {"source_page_id" "s2" "page_id" "s4" "kind" "pfd"})))))))))
(deftest concurrent-shared-page-add-and-save
  (with-database
    (fn [db]
      (let [other (store/open-database! (:path db))]
        (doseq [index (range 3)]
          (let [id (str "page-add-race-" index) original (snapshot)
                _ (store/create-asset! db "drawing" id "并发测试" original "初始")
                plan (store/create-model-migration-plan! db id 1 {"s1" "a" "s2" "a"})
                _ (store/commit-model-migration! db id 1 (:id plan))
                start (promise)
                add (future @start (try (:version (store/add-shared-page! other id 2 "s1" "s3" "pid"))
                                        (catch clojure.lang.ExceptionInfo e (:error/code (ex-data e)))))
                save (future @start (try (:version (store/save-version! db "drawing" id 2 original "并发"))
                                         (catch clojure.lang.ExceptionInfo e (:error/code (ex-data e)))))]
            (deliver start true)
            (is (= #{3 :conflict} #{@add @save}))
            (is (= [3 2 1] (mapv :version (store/list-versions db "drawing" id))))
            (let [saved (store/get-version db "drawing" id 3)]
              (is (= (if (= 3 @add) 3 2) (count (get-in saved [:snapshot "drawing_book" "sheets"]))))
              (is (= (:snapshot saved) (shared-model/restore-snapshot (:draft (store/get-shared-model-revision db id 3))))))))))))
(deftest removing-shared-page-protects-model-and-history
  (with-database
    (fn [db]
      (let [original (snapshot)
            pid-data (pid/proposals {:version 1 :snapshot (base)})
            original (-> original (assoc-in ["drawing_book" "sheets" 1 "snapshot" "pid"] pid-data)
                         (update-in ["drawing_book" "sheets"] conj (sheet "s3" "pfd" (base))))
            _ (store/create-asset! db "drawing" "remove-shared-page" "测试" original "初始")
            plan (store/create-model-migration-plan! db "remove-shared-page" 1 {"s1" "a" "s2" "a" "s3" "b"})
            _ (store/commit-model-migration! db "remove-shared-page" 1 (:id plan))]
        (is (= :invalid (code-of #(store/remove-shared-page! db "remove-shared-page" 2 "missing"))))
        (is (= :invalid (code-of #(store/remove-shared-page! db "remove-shared-page" 2 "s2"))))
        (is (= :invalid (code-of #(store/remove-shared-page! db "remove-shared-page" 2 "s3"))))
        (is (= :invalid (code-of (fn [] (with-redefs [repo/insert-shared-model-revision! (fn [& _] (throw (ex-info "模拟失败" {:error/code :invalid})))]
                                          (store/remove-shared-page! db "remove-shared-page" 2 "s1"))))))
        (is (= 2 (:version (store/get-version db "drawing" "remove-shared-page" nil))))
        (let [saved (store/remove-shared-page! db "remove-shared-page" 2 "s1") next (:snapshot saved)]
          (is (= 3 (:version saved)))
          (is (= "s2" (get-in next ["drawing_book" "active_id"])))
          (is (= ["s2" "s3"] (mapv #(get % "id") (get-in next ["drawing_book" "sheets"]))))
          (is (= {"s2" "a" "s3" "b"} (get-in saved [:shared_model :page_models])))
          (is (= pid-data (get-in next ["drawing_book" "sheets" 0 "snapshot" "pid"])))
          (is (= original (:snapshot (store/get-version db "drawing" "remove-shared-page" 2))))
          (is (= :invalid (code-of #(store/add-shared-page! db "remove-shared-page" 3 "s2" "s1" "pfd"))))
          (is (= :invalid (code-of #(store/add-shared-page! db "remove-shared-page" 3 "s2" "S1" "pfd"))))
          (is (= :conflict (code-of #(store/remove-shared-page! db "remove-shared-page" 2 "s1"))))
          (store/restore-version! db "drawing" "remove-shared-page" 3 2 "恢复旧图册")
          (is (= original (:snapshot (store/get-version db "drawing" "remove-shared-page" 4)))))))))
(deftest shared-page-removal-http-checks-version-and-model
  (with-database
    (fn [db]
      (let [original (snapshot)
            _ (store/create-asset! db "drawing" "http-remove-page" "测试" original "初始")
            plan (store/create-model-migration-plan! db "http-remove-page" 1 {"s1" "a" "s2" "a"})
            _ (store/commit-model-migration! db "http-remove-page" 1 (:id plan))
            handler (web/handler db)
            post (fn [body] (handler {:request-method :post :uri "/api/drawings/http-remove-page/versions/2/shared-pages/remove"
                                      :headers {"content-type" "application/json"} :body (io/input-stream (.getBytes (json/write-str body) "UTF-8"))}))]
        (is (= 422 (:status (post {"page_id" "s1" "extra" true}))))
        (is (= 422 (:status (post {"page_id" "missing"}))))
        (let [result (post {"page_id" "s1"}) body (json/read-str (:body result))]
          (is (= 201 (:status result)))
          (is (= {"s2" "a"} (get-in body ["shared_model" "page_models"])))
          (is (= 409 (:status (post {"page_id" "s1"})))))))))

(deftest concurrent-shared-page-removal-and-save
  (with-database
    (fn [db]
      (let [other (store/open-database! (:path db))]
        (doseq [index (range 3)]
          (let [id (str "page-remove-race-" index) original (snapshot)
                _ (store/create-asset! db "drawing" id "并发测试" original "初始")
                plan (store/create-model-migration-plan! db id 1 {"s1" "a" "s2" "a"})
                _ (store/commit-model-migration! db id 1 (:id plan))
                start (promise)
                remove (future @start (try (:version (store/remove-shared-page! other id 2 "s1"))
                                           (catch clojure.lang.ExceptionInfo e (:error/code (ex-data e)))))
                save (future @start (try (:version (store/save-version! db "drawing" id 2 original "并发"))
                                         (catch clojure.lang.ExceptionInfo e (:error/code (ex-data e)))))]
            (deliver start true)
            (is (= #{3 :conflict} #{@remove @save}))
            (is (= [3 2 1] (mapv :version (store/list-versions db "drawing" id))))
            (let [saved (store/get-version db "drawing" id 3)]
              (is (= (if (= 3 @remove) 1 2) (count (get-in saved [:snapshot "drawing_book" "sheets"]))))
              (is (= (:snapshot saved) (shared-model/restore-snapshot (:draft (store/get-shared-model-revision db id 3))))))))))))
(deftest shared-unit-addition-preserves-history-and-blocks-id-reuse
  (with-database
    (fn [db]
      (let [original (snapshot)
            _ (store/create-asset! db "drawing" "unit-add" "测试" original "初始")
            plan (store/create-model-migration-plan! db "unit-add" 1 {"s1" "a" "s2" "a"})
            _ (store/commit-model-migration! db "unit-add" 1 (:id plan))
            model (get-in (store/get-shared-model-revision db "unit-add" 2) [:draft "models" "a"])
            next (-> model (assoc "schema_version" "0.2.0") (update "units" conj (test-new-unit)))
            preview (store/prepare-shared-unit-addition db "unit-add" 2 "a" next nil "s2")]
        (is (= "unit-new" (:unit_id preview)))
        (is (= 2 (:version (store/get-version db "drawing" "unit-add" nil))))
        (is (= :invalid (code-of (fn [] (with-redefs [repo/insert-shared-model-revision! (fn [& _] (throw (ex-info "模拟失败" {:error/code :invalid})))]
                                          (store/add-shared-unit! db "unit-add" 2 "a" next nil "s1"))))))
        (is (= 2 (:version (store/get-version db "drawing" "unit-add" nil))))
        (let [saved (store/add-shared-unit! db "unit-add" 2 "a" next nil "s2")]
          (is (= 3 (get-in saved [:drawing :version])))
          (is (= (test-new-unit) (last (get-in saved [:drawing :snapshot "case" "units"]))))
          (is (= original (:snapshot (store/get-version db "drawing" "unit-add" 2))))
          (is (= :conflict (code-of #(store/add-shared-unit! db "unit-add" 2 "a" next nil "s1"))))
          (store/restore-version! db "drawing" "unit-add" 3 2 "恢复旧版")
          (let [reused (assoc-in next ["units" 3 "id"] "UNIT-NEW")]
            (is (= :invalid (code-of #(store/prepare-shared-unit-addition db "unit-add" 4 "a" reused nil "s1"))))
            (is (= :invalid (code-of #(store/add-shared-unit! db "unit-add" 4 "a" reused nil "s1"))))
            (is (= 4 (:version (store/get-version db "drawing" "unit-add" nil))))))))))
(deftest shared-unit-addition-http-preview-and-commit
  (with-database
    (fn [db]
      (let [original (snapshot)
            _ (store/create-asset! db "drawing" "http-unit-add" "测试" original "初始")
            plan (store/create-model-migration-plan! db "http-unit-add" 1 {"s1" "a" "s2" "a"})
            _ (store/commit-model-migration! db "http-unit-add" 1 (:id plan))
            model (get-in (store/get-shared-model-revision db "http-unit-add" 2) [:draft "models" "a"])
            next (-> model (assoc "schema_version" "0.2.0") (update "units" conj (test-new-unit)))
            handler (web/handler db)
            post (fn [suffix body] (handler {:request-method :post :uri (str "/api/drawings/http-unit-add/versions/2/shared-models/a/" suffix)
                                             :headers {"content-type" "application/json"} :body (io/input-stream (.getBytes (json/write-str body) "UTF-8"))}))
            preview (post "unit-addition-preview" {"model" next "page_id" "s1"})]
        (is (= 200 (:status preview)))
        (is (= "unit-new" (get (json/read-str (:body preview)) "unit_id")))
        (is (= 2 (:version (store/get-version db "drawing" "http-unit-add" nil))))
        (is (= 422 (:status (post "unit-additions" {"model" (assoc-in next ["units" 3 "ports"] [])}))))
        (is (= 201 (:status (post "unit-additions" {"model" next "page_id" "s1"}))))
        (is (= 409 (:status (post "unit-additions" {"model" next "page_id" "s1"}))))))))
(deftest concurrent-shared-unit-addition-and-save
  (with-database
    (fn [db]
      (let [other (store/open-database! (:path db))]
        (doseq [index (range 3)]
          (let [id (str "unit-add-race-" index) original (snapshot)
                _ (store/create-asset! db "drawing" id "并发测试" original "初始")
                plan (store/create-model-migration-plan! db id 1 {"s1" "a" "s2" "a"})
                _ (store/commit-model-migration! db id 1 (:id plan))
                model (get-in (store/get-shared-model-revision db id 2) [:draft "models" "a"])
                next (-> model (assoc "schema_version" "0.2.0") (update "units" conj (test-new-unit)))
                start (promise)
                add (future @start (try (get-in (store/add-shared-unit! other id 2 "a" next nil "s1") [:drawing :version])
                                        (catch clojure.lang.ExceptionInfo e (:error/code (ex-data e)))))
                save (future @start (try (:version (store/save-version! db "drawing" id 2 original "并发"))
                                         (catch clojure.lang.ExceptionInfo e (:error/code (ex-data e)))))]
            (deliver start true)
            (is (= #{3 :conflict} #{@add @save}))
            (is (= [3 2 1] (mapv :version (store/list-versions db "drawing" id))))
            (let [saved (store/get-version db "drawing" id 3)]
              (is (= (if (= 3 @add) 4 3) (count (get-in saved [:snapshot "case" "units"]))))
              (is (= (:snapshot saved) (shared-model/restore-snapshot (:draft (store/get-shared-model-revision db id 3))))))))))))
(deftest shared-unit-removal-is-atomic-and-protects-identity
  (with-database
    (fn [db]
      (let [content (-> (base) (assoc-in ["case" "schema_version"] "0.2.0")
                        (update-in ["case" "units"] conj (test-new-unit))
                        (assoc "positions" {"unit:unit-new" {"x" 10 "y" 20}}))
            original (assoc content "drawing_book" {"schema_version" "1.0.0" "active_id" "s1"
                                                     "project" {"company" "" "project_name" "" "project_number" "" "client" "" "discipline" ""}
                                                     "sheets" [(sheet "s1" "pfd" content) (sheet "s2" "pid" content)]})
            _ (store/create-asset! db "drawing" "unit-remove" "测试" original "初始")
            plan (store/create-model-migration-plan! db "unit-remove" 1 {"s1" "a" "s2" "a"})
            _ (store/commit-model-migration! db "unit-remove" 1 (:id plan))
            model (get-in (store/get-shared-model-revision db "unit-remove" 2) [:draft "models" "a"])
            next (update model "units" pop)
            preview (store/prepare-shared-unit-removal db "unit-remove" 2 "a" next nil "s2")]
        (is (= "unit-new" (:unit_id preview)))
        (is (= [true true] (mapv :position_will_remove (:affected_pages preview))))
        (is (= :invalid (code-of (fn [] (with-redefs [repo/insert-shared-model-revision! (fn [& _] (throw (ex-info "模拟失败" {:error/code :invalid})))]
                                          (store/remove-shared-unit! db "unit-remove" 2 "a" next nil "s1"))))))
        (is (= 2 (:version (store/get-version db "drawing" "unit-remove" nil))))
        (let [saved (store/remove-shared-unit! db "unit-remove" 2 "a" next nil "s2")]
          (is (= 3 (get-in saved [:drawing :version])))
          (is (nil? (get-in saved [:drawing :snapshot "positions" "unit:unit-new"])))
          (is (= original (:snapshot (store/get-version db "drawing" "unit-remove" 2))))
          (is (= :invalid (code-of #(store/add-shared-unit! db "unit-remove" 3 "a" model nil "s2"))))
          (is (= :conflict (code-of #(store/remove-shared-unit! db "unit-remove" 2 "a" next nil "s1"))))
          (store/restore-version! db "drawing" "unit-remove" 3 2 "恢复旧版")
          (is (= original (:snapshot (store/get-version db "drawing" "unit-remove" 4)))))))))
(deftest shared-unit-removal-http-preview-and-commit
  (with-database
    (fn [db]
      (let [content (-> (base) (assoc-in ["case" "schema_version"] "0.2.0")
                        (update-in ["case" "units"] conj (test-new-unit)))
            original (assoc content "drawing_book" {"schema_version" "1.0.0" "active_id" "s1"
                                                     "project" {"company" "" "project_name" "" "project_number" "" "client" "" "discipline" ""}
                                                     "sheets" [(sheet "s1" "pfd" content) (sheet "s2" "pid" content)]})
            _ (store/create-asset! db "drawing" "http-unit-remove" "测试" original "初始")
            plan (store/create-model-migration-plan! db "http-unit-remove" 1 {"s1" "a" "s2" "a"})
            _ (store/commit-model-migration! db "http-unit-remove" 1 (:id plan))
            model (get-in (store/get-shared-model-revision db "http-unit-remove" 2) [:draft "models" "a"])
            next (update model "units" pop)
            handler (web/handler db)
            post (fn [suffix body] (handler {:request-method :post :uri (str "/api/drawings/http-unit-remove/versions/2/shared-models/a/" suffix)
                                             :headers {"content-type" "application/json"} :body (io/input-stream (.getBytes (json/write-str body) "UTF-8"))}))
            preview (post "unit-removal-preview" {"model" next "page_id" "s1"})]
        (is (= 200 (:status preview)))
        (is (= "unit-new" (get (json/read-str (:body preview)) "removed_unit_id")))
        (is (= 2 (:version (store/get-version db "drawing" "http-unit-remove" nil))))
        (is (= 422 (:status (post "unit-removals" {"model" model}))))
        (is (= 201 (:status (post "unit-removals" {"model" next "page_id" "s1"}))))
        (is (= 409 (:status (post "unit-removals" {"model" next "page_id" "s1"}))))))))
(deftest concurrent-shared-unit-removal-and-save
  (with-database
    (fn [db]
      (let [other (store/open-database! (:path db))]
        (doseq [index (range 3)]
          (let [content (-> (base) (assoc-in ["case" "schema_version"] "0.2.0")
                            (update-in ["case" "units"] conj (test-new-unit)))
                original (assoc content "drawing_book" {"schema_version" "1.0.0" "active_id" "s1"
                                                         "project" {"company" "" "project_name" "" "project_number" "" "client" "" "discipline" ""}
                                                         "sheets" [(sheet "s1" "pfd" content) (sheet "s2" "pid" content)]})
                id (str "unit-remove-race-" index)
                _ (store/create-asset! db "drawing" id "并发测试" original "初始")
                plan (store/create-model-migration-plan! db id 1 {"s1" "a" "s2" "a"})
                _ (store/commit-model-migration! db id 1 (:id plan))
                model (get-in (store/get-shared-model-revision db id 2) [:draft "models" "a"])
                next (update model "units" pop) start (promise)
                remove (future @start (try (get-in (store/remove-shared-unit! other id 2 "a" next nil "s1") [:drawing :version])
                                           (catch clojure.lang.ExceptionInfo e (:error/code (ex-data e)))))
                save (future @start (try (:version (store/save-version! db "drawing" id 2 original "并发"))
                                         (catch clojure.lang.ExceptionInfo e (:error/code (ex-data e)))))]
            (deliver start true)
            (is (= #{3 :conflict} #{@remove @save}))
            (is (= [3 2 1] (mapv :version (store/list-versions db "drawing" id))))
            (let [saved (store/get-version db "drawing" id 3)]
              (is (= (if (= 3 @remove) 3 4) (count (get-in saved [:snapshot "case" "units"]))))
              (is (= (:snapshot saved) (shared-model/restore-snapshot (:draft (store/get-shared-model-revision db id 3))))))))))))
(deftest shared-port-changes-preserve-history-and-block-reuse
  (with-database
    (fn [db]
      (let [original (snapshot)
            _ (store/create-asset! db "drawing" "port-change" "测试" original "初始")
            plan (store/create-model-migration-plan! db "port-change" 1 {"s1" "a" "s2" "a"})
            _ (store/commit-model-migration! db "port-change" 1 (:id plan))
            model (get-in (store/get-shared-model-revision db "port-change" 2) [:draft "models" "a"])
            added (-> model (assoc "schema_version" "0.2.0") (update-in ["units" 0 "ports"] conj (test-new-port)))
            preview (store/prepare-shared-port-change db "port-change" 2 "a" added nil "s2" "add")]
        (is (= ["column-01" "spare"] ((juxt :unit_id :port_id) preview)))
        (is (= :invalid (code-of (fn [] (with-redefs [repo/insert-shared-model-revision! (fn [& _] (throw (ex-info "模拟失败" {:error/code :invalid})))]
                                          (store/change-shared-port! db "port-change" 2 "a" added nil "s1" "add"))))))
        (is (= 2 (:version (store/get-version db "drawing" "port-change" nil))))
        (let [saved (store/change-shared-port! db "port-change" 2 "a" added nil "s2" "add")
              _ (is (= 3 (get-in saved [:drawing :version])))
              removed (update-in added ["units" 0 "ports"] pop)
              deleted (store/change-shared-port! db "port-change" 3 "a" removed nil "s1" "remove")]
          (is (= 4 (get-in deleted [:drawing :version])))
          (is (= original (:snapshot (store/get-version db "drawing" "port-change" 2))))
          (is (= :invalid (code-of #(store/change-shared-port! db "port-change" 4 "a" added nil "s1" "add"))))
          (is (= :conflict (code-of #(store/change-shared-port! db "port-change" 3 "a" removed nil "s1" "remove"))))
          (store/restore-version! db "drawing" "port-change" 4 3 "恢复端口")
          (is (= (test-new-port) (last (get-in (store/get-version db "drawing" "port-change" 5) [:snapshot "case" "units" 0 "ports"])))))))))
(deftest shared-port-change-http-preview-and-commit
  (with-database
    (fn [db]
      (let [original (snapshot)
            _ (store/create-asset! db "drawing" "http-port-change" "测试" original "初始")
            plan (store/create-model-migration-plan! db "http-port-change" 1 {"s1" "a" "s2" "a"})
            _ (store/commit-model-migration! db "http-port-change" 1 (:id plan))
            model (get-in (store/get-shared-model-revision db "http-port-change" 2) [:draft "models" "a"])
            added (-> model (assoc "schema_version" "0.2.0") (update-in ["units" 0 "ports"] conj (test-new-port)))
            handler (web/handler db)
            post (fn [suffix body] (handler {:request-method :post :uri (str "/api/drawings/http-port-change/versions/2/shared-models/a/" suffix)
                                             :headers {"content-type" "application/json"} :body (io/input-stream (.getBytes (json/write-str body) "UTF-8"))}))
            preview (post "port-change-preview" {"model" added "operation" "add" "page_id" "s1"})]
        (is (= 200 (:status preview)))
        (is (= "spare" (get (json/read-str (:body preview)) "port_id")))
        (is (= 2 (:version (store/get-version db "drawing" "http-port-change" nil))))
        (is (= 422 (:status (post "port-changes" {"model" added "operation" "invalid"}))))
        (is (= 201 (:status (post "port-changes" {"model" added "operation" "add" "page_id" "s1"}))))
        (is (= 409 (:status (post "port-changes" {"model" added "operation" "add" "page_id" "s1"}))))))))
(deftest concurrent-shared-port-change-and-save
  (with-database
    (fn [db]
      (let [other (store/open-database! (:path db))]
        (doseq [index (range 3)]
          (let [id (str "port-change-race-" index) original (snapshot)
                _ (store/create-asset! db "drawing" id "并发测试" original "初始")
                plan (store/create-model-migration-plan! db id 1 {"s1" "a" "s2" "a"})
                _ (store/commit-model-migration! db id 1 (:id plan))
                model (get-in (store/get-shared-model-revision db id 2) [:draft "models" "a"])
                next (-> model (assoc "schema_version" "0.2.0") (update-in ["units" 0 "ports"] conj (test-new-port)))
                start (promise)
                change (future @start (try (get-in (store/change-shared-port! other id 2 "a" next nil "s1" "add") [:drawing :version])
                                           (catch clojure.lang.ExceptionInfo e (:error/code (ex-data e)))))
                save (future @start (try (:version (store/save-version! db "drawing" id 2 original "并发"))
                                         (catch clojure.lang.ExceptionInfo e (:error/code (ex-data e)))))]
            (deliver start true)
            (is (= #{3 :conflict} #{@change @save}))
            (is (= [3 2 1] (mapv :version (store/list-versions db "drawing" id))))
            (let [saved (store/get-version db "drawing" id 3)]
              (is (= (if (= 3 @change) 4 3) (count (get-in saved [:snapshot "case" "units" 0 "ports"]))))
              (is (= (:snapshot saved) (shared-model/restore-snapshot (:draft (store/get-shared-model-revision db id 3))))))))))))
(deftest shared-stream-changes-preserve-history-and-block-reuse
  (with-database
    (fn [db]
      (let [content (-> (base) (assoc-in ["case" "schema_version"] "0.2.0") (update-in ["case" "units"] conj (test-new-unit)))
            original (assoc content "drawing_book" {"schema_version" "1.0.0" "active_id" "s1"
                                                     "project" {"company" "" "project_name" "" "project_number" "" "client" "" "discipline" ""}
                                                     "sheets" [(sheet "s1" "pfd" content) (sheet "s2" "pid" content)]})
            _ (store/create-asset! db "drawing" "stream-change" "测试" original "初始")
            plan (store/create-model-migration-plan! db "stream-change" 1 {"s1" "a" "s2" "a"})
            _ (store/commit-model-migration! db "stream-change" 1 (:id plan))
            model (get-in (store/get-shared-model-revision db "stream-change" 2) [:draft "models" "a"])
            added (update model "streams" conj (test-new-stream))
            preview (store/prepare-shared-stream-change db "stream-change" 2 "a" added nil "s2" "add")]
        (is (= "stream-new" (:stream_id preview)))
        (is (= :invalid (code-of (fn [] (with-redefs [repo/insert-shared-model-revision! (fn [& _] (throw (ex-info "模拟失败" {:error/code :invalid})))]
                                          (store/change-shared-stream! db "stream-change" 2 "a" added nil "s1" "add"))))))
        (is (= 2 (:version (store/get-version db "drawing" "stream-change" nil))))
        (let [saved (store/change-shared-stream! db "stream-change" 2 "a" added nil "s2" "add")
              _ (is (= 3 (get-in saved [:drawing :version])))
              deleted (store/change-shared-stream! db "stream-change" 3 "a" model nil "s1" "remove")]
          (is (= 4 (get-in deleted [:drawing :version])))
          (is (= original (:snapshot (store/get-version db "drawing" "stream-change" 2))))
          (is (= :invalid (code-of #(store/change-shared-stream! db "stream-change" 4 "a" added nil "s1" "add"))))
          (is (= :conflict (code-of #(store/change-shared-stream! db "stream-change" 3 "a" model nil "s1" "remove"))))
          (store/restore-version! db "drawing" "stream-change" 4 3 "恢复物流")
          (is (= (test-new-stream) (last (get-in (store/get-version db "drawing" "stream-change" 5) [:snapshot "case" "streams"])))))))))
(deftest shared-stream-change-http-preview-and-commit
  (with-database
    (fn [db]
      (let [content (-> (base) (assoc-in ["case" "schema_version"] "0.2.0") (update-in ["case" "units"] conj (test-new-unit)))
            original (assoc content "drawing_book" {"schema_version" "1.0.0" "active_id" "s1"
                                                     "project" {"company" "" "project_name" "" "project_number" "" "client" "" "discipline" ""}
                                                     "sheets" [(sheet "s1" "pfd" content) (sheet "s2" "pid" content)]})
            _ (store/create-asset! db "drawing" "http-stream-change" "测试" original "初始")
            plan (store/create-model-migration-plan! db "http-stream-change" 1 {"s1" "a" "s2" "a"})
            _ (store/commit-model-migration! db "http-stream-change" 1 (:id plan))
            model (get-in (store/get-shared-model-revision db "http-stream-change" 2) [:draft "models" "a"])
            added (update model "streams" conj (test-new-stream))
            handler (web/handler db)
            post (fn [suffix body] (handler {:request-method :post :uri (str "/api/drawings/http-stream-change/versions/2/shared-models/a/" suffix)
                                             :headers {"content-type" "application/json"} :body (io/input-stream (.getBytes (json/write-str body) "UTF-8"))}))
            preview (post "stream-change-preview" {"model" added "operation" "add" "page_id" "s1"})]
        (is (= 200 (:status preview)))
        (is (= "stream-new" (get (json/read-str (:body preview)) "stream_change_id")))
        (is (= 2 (:version (store/get-version db "drawing" "http-stream-change" nil))))
        (is (= 422 (:status (post "stream-changes" {"model" added "operation" "invalid"}))))
        (is (= 201 (:status (post "stream-changes" {"model" added "operation" "add" "page_id" "s1"}))))
        (is (= 409 (:status (post "stream-changes" {"model" added "operation" "add" "page_id" "s1"}))))))))
(deftest concurrent-shared-stream-change-and-save
  (with-database
    (fn [db]
      (let [other (store/open-database! (:path db))]
        (doseq [index (range 3)]
          (let [content (-> (base) (assoc-in ["case" "schema_version"] "0.2.0") (update-in ["case" "units"] conj (test-new-unit)))
                original (assoc content "drawing_book" {"schema_version" "1.0.0" "active_id" "s1"
                                                         "project" {"company" "" "project_name" "" "project_number" "" "client" "" "discipline" ""}
                                                         "sheets" [(sheet "s1" "pfd" content) (sheet "s2" "pid" content)]})
                id (str "stream-change-race-" index)
                _ (store/create-asset! db "drawing" id "并发测试" original "初始")
                plan (store/create-model-migration-plan! db id 1 {"s1" "a" "s2" "a"})
                _ (store/commit-model-migration! db id 1 (:id plan))
                model (get-in (store/get-shared-model-revision db id 2) [:draft "models" "a"])
                next (update model "streams" conj (test-new-stream)) start (promise)
                change (future @start (try (get-in (store/change-shared-stream! other id 2 "a" next nil "s1" "add") [:drawing :version])
                                           (catch clojure.lang.ExceptionInfo e (:error/code (ex-data e)))))
                save (future @start (try (:version (store/save-version! db "drawing" id 2 original "并发"))
                                         (catch clojure.lang.ExceptionInfo e (:error/code (ex-data e)))))]
            (deliver start true)
            (is (= #{3 :conflict} #{@change @save}))
            (is (= [3 2 1] (mapv :version (store/list-versions db "drawing" id))))
            (let [saved (store/get-version db "drawing" id 3)]
              (is (= (if (= 3 @change) 6 5) (count (get-in saved [:snapshot "case" "streams"]))))
              (is (= (:snapshot saved) (shared-model/restore-snapshot (:draft (store/get-shared-model-revision db id 3))))))))))))
(deftest shared-port-geometry-is-atomic-and-preserves-history
  (with-database
    (fn [db]
      (let [content (assoc (base) "routes" {"stream:feed" [{"x" 1 "y" 2}]})
            original (assoc content "drawing_book" {"schema_version" "1.0.0" "active_id" "s1"
                                                     "project" {"company" "" "project_name" "" "project_number" "" "client" "" "discipline" ""}
                                                     "sheets" [(sheet "s1" "pfd" content) (sheet "s2" "pid" content)]})
            _ (store/create-asset! db "drawing" "port-geometry" "测试" original "初始")
            plan (store/create-model-migration-plan! db "port-geometry" 1 {"s1" "a" "s2" "a"})
            _ (store/commit-model-migration! db "port-geometry" 1 (:id plan))
            model (get-in (store/get-shared-model-revision db "port-geometry" 2) [:draft "models" "a"])
            next (-> model (assoc "schema_version" "0.2.0") (assoc-in ["units" 0 "ports" 0 "side"] "top")
                     (assoc-in ["units" 0 "ports" 0 "field_provenance" "side"] {"origin" "manual" "original_json" "null" "original_origin" "unknown"}))
            preview (store/prepare-shared-port-geometry db "port-geometry" 2 "a" next nil "s2")]
        (is (= ["column-01" "feed"] ((juxt :unit_id :port_id) preview)))
        (is (= [["stream:feed"] ["stream:feed"]] (mapv :routes_will_reset (:affected_pages preview))))
        (is (= :invalid (code-of (fn [] (with-redefs [repo/insert-shared-model-revision! (fn [& _] (throw (ex-info "模拟失败" {:error/code :invalid})))]
                                          (store/change-shared-port-geometry! db "port-geometry" 2 "a" next nil "s1"))))))
        (is (= 2 (:version (store/get-version db "drawing" "port-geometry" nil))))
        (let [saved (store/change-shared-port-geometry! db "port-geometry" 2 "a" next nil "s2")]
          (is (= 3 (get-in saved [:drawing :version])))
          (is (nil? (get-in saved [:drawing :snapshot "routes" "stream:feed"])))
          (is (= original (:snapshot (store/get-version db "drawing" "port-geometry" 2))))
          (is (= :conflict (code-of #(store/change-shared-port-geometry! db "port-geometry" 2 "a" next nil "s1"))))
          (store/restore-version! db "drawing" "port-geometry" 3 2 "恢复旧版")
          (is (= original (:snapshot (store/get-version db "drawing" "port-geometry" 4)))))))))
(deftest shared-port-geometry-http-preview-and-commit
  (with-database
    (fn [db]
      (let [original (snapshot)
            _ (store/create-asset! db "drawing" "http-port-geometry" "测试" original "初始")
            plan (store/create-model-migration-plan! db "http-port-geometry" 1 {"s1" "a" "s2" "a"})
            _ (store/commit-model-migration! db "http-port-geometry" 1 (:id plan))
            model (get-in (store/get-shared-model-revision db "http-port-geometry" 2) [:draft "models" "a"])
            next (-> model (assoc "schema_version" "0.2.0") (assoc-in ["units" 0 "ports" 0 "side"] "top")
                     (assoc-in ["units" 0 "ports" 0 "field_provenance" "side"] {"origin" "manual" "original_json" "null" "original_origin" "unknown"}))
            handler (web/handler db)
            post (fn [suffix body] (handler {:request-method :post :uri (str "/api/drawings/http-port-geometry/versions/2/shared-models/a/" suffix)
                                             :headers {"content-type" "application/json"} :body (io/input-stream (.getBytes (json/write-str body) "UTF-8"))}))
            preview (post "port-geometry-preview" {"model" next "page_id" "s1"})]
        (is (= 200 (:status preview)))
        (is (= "feed" (get (json/read-str (:body preview)) "geometry_port_id")))
        (is (= 2 (:version (store/get-version db "drawing" "http-port-geometry" nil))))
        (is (= 422 (:status (post "port-geometries" {"model" model}))))
        (is (= 201 (:status (post "port-geometries" {"model" next "page_id" "s1"}))))
        (is (= 409 (:status (post "port-geometries" {"model" next "page_id" "s1"}))))))))
(deftest concurrent-shared-port-geometry-and-save
  (with-database
    (fn [db]
      (let [other (store/open-database! (:path db))]
        (doseq [index (range 3)]
          (let [id (str "port-geometry-race-" index) original (snapshot)
                _ (store/create-asset! db "drawing" id "并发测试" original "初始")
                plan (store/create-model-migration-plan! db id 1 {"s1" "a" "s2" "a"})
                _ (store/commit-model-migration! db id 1 (:id plan))
                model (get-in (store/get-shared-model-revision db id 2) [:draft "models" "a"])
                next (-> model (assoc "schema_version" "0.2.0") (assoc-in ["units" 0 "ports" 0 "side"] "top")
                         (assoc-in ["units" 0 "ports" 0 "field_provenance" "side"] {"origin" "manual" "original_json" "null" "original_origin" "unknown"}))
                start (promise)
                change (future @start (try (get-in (store/change-shared-port-geometry! other id 2 "a" next nil "s1") [:drawing :version])
                                           (catch clojure.lang.ExceptionInfo e (:error/code (ex-data e)))))
                save (future @start (try (:version (store/save-version! db "drawing" id 2 original "并发"))
                                         (catch clojure.lang.ExceptionInfo e (:error/code (ex-data e)))))]
            (deliver start true)
            (is (= #{3 :conflict} #{@change @save}))
            (is (= [3 2 1] (mapv :version (store/list-versions db "drawing" id))))
            (let [saved (store/get-version db "drawing" id 3)]
              (is (= (if (= 3 @change) "top" nil) (get-in saved [:snapshot "case" "units" 0 "ports" 0 "side"])))
              (is (= (:snapshot saved) (shared-model/restore-snapshot (:draft (store/get-shared-model-revision db id 3))))))))))))
(deftest concurrent-shared-unit-type-and-save
  (with-database
    (fn [db]
      (let [other (store/open-database! (:path db))]
        (doseq [index (range 3)]
          (let [id (str "unit-type-race-" index) original (snapshot)
                _ (store/create-asset! db "drawing" id "并发测试" original "初始")
                plan (store/create-model-migration-plan! db id 1 {"s1" "a" "s2" "a"})
                _ (store/commit-model-migration! db id 1 (:id plan))
                model (get-in (store/get-shared-model-revision db id 2) [:draft "models" "a"])
                next (-> model (assoc "schema_version" "0.2.0") (assoc-in ["units" 0 "type"] "pump")
                         (assoc-in ["units" 0 "field_provenance" "type"] {"origin" "manual" "original_json" "\"distillation-column\"" "original_origin" "unknown"}))
                start (promise)
                change (future @start (try (get-in (store/change-shared-unit-type! other id 2 "a" next nil "s1") [:drawing :version])
                                           (catch clojure.lang.ExceptionInfo e (:error/code (ex-data e)))))
                save (future @start (try (:version (store/save-version! db "drawing" id 2 original "并发"))
                                         (catch clojure.lang.ExceptionInfo e (:error/code (ex-data e)))))]
            (deliver start true)
            (is (= #{3 :conflict} #{@change @save}))
            (is (= [3 2 1] (mapv :version (store/list-versions db "drawing" id))))
            (let [saved (store/get-version db "drawing" id 3)]
              (is (= (if (= 3 @change) "pump" "distillation-column") (get-in saved [:snapshot "case" "units" 0 "type"])))
              (is (= (:snapshot saved) (shared-model/restore-snapshot (:draft (store/get-shared-model-revision db id 3))))))))))))
(deftest shared-unit-type-change-is-atomic-and-preserves-history
  (with-database
    (fn [db]
      (let [content (assoc (base) "routes" {"stream:feed" [{"x" 1 "y" 2}]})
            original (assoc content "drawing_book" {"schema_version" "1.0.0" "active_id" "s1"
                                                     "project" {"company" "" "project_name" "" "project_number" "" "client" "" "discipline" ""}
                                                     "sheets" [(sheet "s1" "pfd" content) (sheet "s2" "pid" content)]})
            _ (store/create-asset! db "drawing" "unit-type" "测试" original "初始")
            plan (store/create-model-migration-plan! db "unit-type" 1 {"s1" "a" "s2" "a"})
            _ (store/commit-model-migration! db "unit-type" 1 (:id plan))
            model (get-in (store/get-shared-model-revision db "unit-type" 2) [:draft "models" "a"])
            next (-> model (assoc "schema_version" "0.2.0") (assoc-in ["units" 0 "type"] "pump")
                     (assoc-in ["units" 0 "field_provenance" "type"] {"origin" "manual" "original_json" "\"distillation-column\"" "original_origin" "unknown"}))
            preview (store/prepare-shared-unit-type db "unit-type" 2 "a" next nil "s2")]
        (is (= "column-01" (:unit_id preview)))
        (is (= [["stream:feed"] ["stream:feed"]] (mapv :routes_will_reset (:affected_pages preview))))
        (is (= :invalid (code-of (fn [] (with-redefs [repo/insert-shared-model-revision! (fn [& _] (throw (ex-info "模拟失败" {:error/code :invalid})))]
                                          (store/change-shared-unit-type! db "unit-type" 2 "a" next nil "s1"))))))
        (is (= 2 (:version (store/get-version db "drawing" "unit-type" nil))))
        (let [saved (store/change-shared-unit-type! db "unit-type" 2 "a" next nil "s2")]
          (is (= 3 (get-in saved [:drawing :version])))
          (is (nil? (get-in saved [:drawing :snapshot "routes" "stream:feed"])))
          (is (= original (:snapshot (store/get-version db "drawing" "unit-type" 2))))
          (is (= :conflict (code-of #(store/change-shared-unit-type! db "unit-type" 2 "a" next nil "s1"))))
          (store/restore-version! db "drawing" "unit-type" 3 2 "恢复旧版")
          (is (= original (:snapshot (store/get-version db "drawing" "unit-type" 4)))))))))
(deftest shared-unit-type-http-preview-and-commit
  (with-database
    (fn [db]
      (let [original (snapshot)
            _ (store/create-asset! db "drawing" "http-unit-type" "测试" original "初始")
            plan (store/create-model-migration-plan! db "http-unit-type" 1 {"s1" "a" "s2" "a"})
            _ (store/commit-model-migration! db "http-unit-type" 1 (:id plan))
            model (get-in (store/get-shared-model-revision db "http-unit-type" 2) [:draft "models" "a"])
            next (-> model (assoc "schema_version" "0.2.0") (assoc-in ["units" 0 "type"] "pump")
                     (assoc-in ["units" 0 "field_provenance" "type"] {"origin" "manual" "original_json" "\"distillation-column\"" "original_origin" "unknown"}))
            handler (web/handler db)
            post (fn [suffix body] (handler {:request-method :post :uri (str "/api/drawings/http-unit-type/versions/2/shared-models/a/" suffix)
                                             :headers {"content-type" "application/json"} :body (io/input-stream (.getBytes (json/write-str body) "UTF-8"))}))
            preview (post "unit-type-preview" {"model" next "page_id" "s1"})]
        (is (= 200 (:status preview)))
        (is (= "column-01" (get (json/read-str (:body preview)) "type_unit_id")))
        (is (= 2 (:version (store/get-version db "drawing" "http-unit-type" nil))))
        (is (= 422 (:status (post "unit-types" {"model" model}))))
        (is (= 201 (:status (post "unit-types" {"model" next "page_id" "s1"}))))
        (is (= 409 (:status (post "unit-types" {"model" next "page_id" "s1"}))))))))
(deftest shared-migration-rolls-back-after-version-insertion
  (with-database
    (fn [db]
      (let [original (snapshot)
            _ (store/create-asset! db "drawing" "rollback-test" "测试" original "初始")
            plan (store/create-model-migration-plan! db "rollback-test" 1 {"s1" "a" "s2" "a"})]
        (is (= :invalid
               (code-of (fn [] (with-redefs [repo/insert-shared-model-revision! (fn [& _] (throw (ex-info "模拟失败" {:error/code :invalid})))]
                                 (store/commit-model-migration! db "rollback-test" 1 (:id plan)))))))
        (is (= 1 (:version (store/get-version db "drawing" "rollback-test" nil))))
        (is (= [1] (mapv :version (store/list-versions db "drawing" "rollback-test"))))
        (is (= :not-found (code-of #(store/get-shared-model-revision db "rollback-test" 2))))
        (is (= 2 (:version (store/commit-model-migration! db "rollback-test" 1 (:id plan)))))))))

(deftest concurrent-migration-and-drawing-save
  (with-database
    (fn [db]
      (let [other (store/open-database! (:path db))]
        (doseq [index (range 5)]
          (let [id (str "migration-race-" index) original (snapshot) start (promise)
                _ (store/create-asset! db "drawing" id "并发测试" original "初始")
                plan (store/create-model-migration-plan! db id 1 {"s1" "a" "s2" "a"})
                commit (future @start
                               (try (:version (store/commit-model-migration! other id 1 (:id plan)))
                                    (catch clojure.lang.ExceptionInfo e (:error/code (ex-data e)))))
                save (future @start
                             (try (:version (store/save-version! db "drawing" id 1 original "并发"))
                                  (catch clojure.lang.ExceptionInfo e (:error/code (ex-data e)))))]
            (deliver start true)
            (is (= #{2 :conflict} #{@commit @save}))
            (is (= [2 1] (mapv :version (store/list-versions db "drawing" id))))
            (is (= original (:snapshot (store/get-version db "drawing" id 2))))
            (if (= 2 @commit)
              (is (= original (shared-model/restore-snapshot (:draft (store/get-shared-model-revision db id 2)))))
              (is (= :not-found (code-of #(store/get-shared-model-revision db id 2)))))))))))

(deftest shared-migration-and-update-http
  (with-database
    (fn [db]
      (let [original (snapshot)
            _ (store/create-asset! db "drawing" "http-shared" "测试" original "初始")
            plan (store/create-model-migration-plan! db "http-shared" 1 {"s1" "shared-a" "s2" "shared-a"})
            handler (web/handler db)
            post (fn [path body] (handler {:request-method :post :uri path :headers {"content-type" "application/json"}
                                           :body (java.io.ByteArrayInputStream. (.getBytes (json/write-str body) java.nio.charset.StandardCharsets/UTF_8))}))
            commit (post "/api/drawings/http-shared/versions/1/model-migration-commit" {"plan_id" (:id plan)})
            committed (json/read-str (:body commit))
            model (get-in (store/get-shared-model-revision db "http-shared" 2) [:draft "models" "shared-a"])
            changed (assoc-in model ["units" 0 "name"] "接口修改")
            preview (post "/api/drawings/http-shared/versions/2/shared-models/shared-a/preview" {"model" changed})
            report (json/read-str (:body preview))
            invalid (post "/api/drawings/http-shared/versions/2/shared-models/shared-a/updates" {"model" (assoc-in model ["units" 0 "type"] "pump")})
            applied (post "/api/drawings/http-shared/versions/2/shared-models/shared-a/updates" {"model" changed})
            saved (json/read-str (:body applied))]
        (is (= 201 (:status commit)))
        (is (= "shared-a" (get-in committed ["shared_model" "page_models" "s1"])))
        (is (= 200 (:status preview)))
        (is (= "/units[id=column-01]/name" (get-in report ["differences" "items" 0 "path"])))
        (is (= ["s1" "s2"] (mapv #(get % "sheet_id") (get report "affected_pages"))))
        (is (= 422 (:status invalid)))
        (is (= 201 (:status applied)))
        (is (= 3 (get-in saved ["drawing" "version"])))
        (is (= "接口修改" (get-in saved ["drawing" "snapshot" "drawing_book" "sheets" 1 "snapshot" "case" "units" 0 "name"])))
        (is (= 409 (:status (post "/api/drawings/http-shared/versions/2/shared-models/shared-a/updates" {"model" changed}))))
        (is (= [3 2 1] (mapv :version (store/list-versions db "drawing" "http-shared"))))))))

(deftest shared-update-preserves-only-valid-active-page-journal
  (with-database
    (fn [db]
      (let [original (snapshot)
            _ (store/create-asset! db "drawing" "journal-shared" "测试" original "初始")
            plan (store/create-model-migration-plan! db "journal-shared" 1 {"s1" "a" "s2" "a"})
            _ (store/commit-model-migration! db "journal-shared" 1 (:id plan))
            model (get-in (store/get-shared-model-revision db "journal-shared" 2) [:draft "models" "a"])
            changed (assoc-in model ["units" 0 "name"] "修改名称")
            entry {"event" ":apply-label" "timestamp" "2026-11-20T00:00:00Z" "editor" nil "reason" nil
                   "changes" [{"path" ["case" "units" 0 "name"] "before_present" true "before_json" "\"精馏塔\""
                               "after_present" true "after_json" "\"修改名称\""}]}
            invalid (assoc-in entry ["changes" 0 "path"] ["positions" "unit:column-01" "x"])
            malformed (assoc-in entry ["changes" 0 "path"] 3)]
        (is (= :invalid (code-of #(store/prepare-shared-model-update db "journal-shared" 2 "a" changed [invalid]))))
        (is (= :invalid (code-of #(store/prepare-shared-model-update db "journal-shared" 2 "a" changed [malformed]))))
        (is (= 2 (:version (store/get-version db "drawing" "journal-shared" nil))))
        (let [saved (:drawing (store/update-shared-model! db "journal-shared" 2 "a" changed [entry]))
              snap (:snapshot saved)
              changed-again (assoc-in changed ["units" 0 "name"] "再次修改")]
          (is (= [entry] (get snap "edit_journal")))
          (is (= [entry] (get-in snap ["drawing_book" "sheets" 0 "snapshot" "edit_journal"])))
          (is (nil? (get-in snap ["drawing_book" "sheets" 1 "snapshot" "edit_journal"])))
          (is (= :invalid (code-of #(store/prepare-shared-model-update db "journal-shared" 3 "a" changed-again []))))
          (is (= 3 (:version (store/get-version db "drawing" "journal-shared" nil)))))))))

(deftest shared-update-from-a-nonactive-saved-page
  (with-database
    (fn [db]
      (let [pid-data (-> (pid/proposals {:version 1 :snapshot (base)})
                         (assoc-in ["items" 0 "status"] "confirmed")
                         (assoc-in ["items" 0 "reviewer"] "测试人员"))
            original (assoc-in (snapshot) ["drawing_book" "sheets" 1 "snapshot" "pid"] pid-data)
            _ (store/create-asset! db "drawing" "selected-page" "测试" original "初始")
            plan (store/create-model-migration-plan! db "selected-page" 1 {"s1" "a" "s2" "a"})
            _ (store/commit-model-migration! db "selected-page" 1 (:id plan))
            model (get-in (store/get-shared-model-revision db "selected-page" 2) [:draft "models" "a"])
            changed (assoc-in model ["units" 0 "name"] "第二页修改")
            entry {"event" ":apply-label" "timestamp" "2026-11-20T00:00:00Z" "editor" nil "reason" nil
                   "changes" [{"path" ["case" "units" 0 "name"] "before_present" true "before_json" "\"精馏塔\""
                               "after_present" true "after_json" "\"第二页修改\""}]}]
        (is (= :invalid (code-of #(store/prepare-shared-model-update db "selected-page" 2 "a" changed [entry] "missing"))))
        (let [saved (:drawing (store/update-shared-model! db "selected-page" 2 "a" changed [entry] "s2"))
              snap (:snapshot saved)]
          (is (= "s2" (get-in snap ["drawing_book" "active_id"])))
          (is (= "第二页修改" (get-in snap ["case" "units" 0 "name"])))
          (is (= "needs-review" (get-in snap ["pid" "items" 0 "status"])))
          (is (= [entry] (get snap "edit_journal")))
          (is (= [entry] (get-in snap ["drawing_book" "sheets" 1 "snapshot" "edit_journal"])))
          (is (nil? (get-in snap ["drawing_book" "sheets" 0 "snapshot" "edit_journal"])))
          (is (= original (:snapshot (store/get-version db "drawing" "selected-page" 2)))))))))

(deftest evidence-respects-explicit-independent-models
  (with-database
    (fn [db]
      (let [different (assoc-in (snapshot) ["drawing_book" "sheets" 1 "snapshot" "case" "units" 0 "name"] "独立模型名称")
            has-divergence? (fn [report] (boolean (some #(= "CASE_SNAPSHOT_DIVERGENCE" (:code %)) (:issues report))))
            _ (store/create-asset! db "drawing" "evidence-groups" "测试" different "初始")
            plan (store/create-model-migration-plan! db "evidence-groups" 1 {"s1" "a" "s2" "b"})
            _ (store/commit-model-migration! db "evidence-groups" 1 (:id plan))
            saved (store/get-drawing-evidence db "evidence-groups" 2)]
        (is (has-divergence? (evidence/build nil different nil nil)))
        (is (not (has-divergence? (evidence/build nil different nil nil {"s1" "a" "s2" "b"}))))
        (is (has-divergence? (evidence/build nil different nil nil {"s1" "a" "s2" "a"})))
        (is (has-divergence? (evidence/build nil different nil nil {"s1" "a"})))
        (is (not-any? #(= "CASE_SNAPSHOT_DIVERGENCE" (get % "code")) (get-in saved [:evidence "issues"])))
        (is (not-any? #(= "CASE_SNAPSHOT_DIVERGENCE" (:code %)) (:current_issues saved)))
        (store/save-version! db "drawing" "evidence-groups" 2 different "图面保存")
        (is (not-any? #(= "CASE_SNAPSHOT_DIVERGENCE" (get % "code")) (get-in (store/get-drawing-evidence db "evidence-groups" 3) [:evidence "issues"])))
        (store/restore-version! db "drawing" "evidence-groups" 3 2 "恢复共享版本")
        (is (not-any? #(= "CASE_SNAPSHOT_DIVERGENCE" (get % "code")) (get-in (store/get-drawing-evidence db "evidence-groups" 4) [:evidence "issues"])))
        (is (some #(= "CASE_SNAPSHOT_DIVERGENCE" (get % "code")) (get-in (store/get-drawing-evidence db "evidence-groups" 1) [:evidence "issues"])))))))

(deftest shared-book-exchange-and-atomic-import
  (with-database
    (fn [db]
      (let [original (snapshot) book (get original "drawing_book") assignments {"s1" "a" "s2" "a"}
            handler (web/handler db)
            post (fn [uri body] (handler {:request-method :post :uri uri :headers {"content-type" "application/json"}
                                          :body (java.io.ByteArrayInputStream. (.getBytes (json/write-str body) java.nio.charset.StandardCharsets/UTF_8))}))
            v2 {"format" "aspen-drawing-book/v2" "book" book "page_models" assignments}
            validated (post "/api/drawing-book/validate" v2)
            parsed (json/read-str (:body validated))
            bad (assoc-in v2 ["book" "sheets" 1 "snapshot" "case" "units" 0 "name"] "不一致")
            created (post "/api/assets/drawing" {"name" "导入测试" "snapshot" original "shared_assignments" assignments})
            result (json/read-str (:body created))
            id (get result "id")]
        (is (= 200 (:status validated)))
        (is (= assignments (get parsed "page_models")))
        (is (= "aspen-drawing-book/v2" (get parsed "format")))
        (is (= 422 (:status (post "/api/drawing-book/validate" bad))))
        (is (= 422 (:status (post "/api/drawing-book/validate" (assoc v2 "unknown" true)))))
        (is (= 422 (:status (post "/api/drawing-book/validate" (assoc v2 "page_models" {"s1" "a"})))))
        (is (= 201 (:status created)))
        (is (= assignments (get-in result ["shared_model" "page_models"])))
        (is (= original (:snapshot (store/get-version db "drawing" id 1))))
        (is (= "migrated" (:status (first (store/list-model-migration-plans db id)))))
        (is (= :invalid (code-of #(store/create-asset! db "drawing" "bad-import" "测试" original "导入" nil {"s1" "a"}))))
        (is (not-any? #(= "bad-import" (:id %)) (store/list-assets db "drawing")))))))

(deftest book-contract-and-import
  (let [good (snapshot) book (get good "drawing_book")
        body {"format" "aspen-drawing-book/v1" "book" book}
        request (fn [value]
                  ((web/handler) {:request-method :post :uri "/api/drawing-book/validate"
                                  :headers {"content-type" "application/json"}
                                  :body (java.io.ByteArrayInputStream. (.getBytes (json/write-str value) java.nio.charset.StandardCharsets/UTF_8))}))]
    (is (nil? (contract/validate-snapshot "drawing" good)))
    (is (some? (contract/validate-snapshot "drawing" (assoc-in good ["drawing_book" "active_id"] "missing"))))
    (is (some? (contract/validate-snapshot "drawing" (assoc-in good ["drawing_book" "sheets" 1 "id"] "s1"))))
    (is (some? (contract/validate-snapshot "drawing" (assoc-in good ["drawing_book" "sheets" 0 "snapshot" "positions" "unit:column-01"] {"x" 5 "y" 6}))))
    (is (some? (contract/validate-snapshot "drawing" (assoc-in good ["drawing_book" "sheets" 0 "snapshot" "drawing_book"] book))))
    (is (= 200 (:status (request body))))
    (is (= 422 (:status (request (assoc-in body ["book" "active_id"] "missing")))))))

(deftest independent-sheets-and-pid-history
  (with-database
    (fn [db]
      (let [start (snapshot)
            _ (store/create-asset! db "drawing" "book-test" "图册" start "初始")
            pid-active (assoc-in start ["drawing_book" "active_id"] "s2")
            _ (store/save-version! db "drawing" "book-test" 1 pid-active "切换页面")
            draft (pid/proposals {:version 2 :snapshot pid-active})
            with-pid (-> pid-active (assoc "pid" draft) (assoc-in ["drawing_book" "sheets" 1 "snapshot" "pid"] draft))
            _ (store/save-version! db "drawing" "book-test" 2 with-pid "生成候选")
            switch-back (-> with-pid (assoc "pid" nil) (assoc-in ["drawing_book" "active_id"] "s1"))
            saved (store/save-version! db "drawing" "book-test" 3 switch-back "切回 PFD")
            dropped (update-in switch-back ["drawing_book" "sheets"] #(subvec % 0 1))
            erased (assoc-in switch-back ["drawing_book" "sheets" 1 "snapshot" "pid"] nil)]
        (is (= 4 (:version saved)))
        (is (= draft (get-in saved [:snapshot "drawing_book" "sheets" 1 "snapshot" "pid"])))
        (is (= :invalid (code-of #(store/save-version! db "drawing" "book-test" 4 dropped "删除带候选的页"))))
        (is (= :invalid (code-of #(store/save-version! db "drawing" "book-test" 4 erased "清除候选"))))
        (is (= :invalid (code-of #(store/save-version! db "drawing" "book-test" 4 (assoc-in switch-back ["drawing_book" "sheets" 1 "kind"] "pfd") "改变图种"))))
        (is (= 2 (count (get-in (store/get-version db "drawing" "book-test" 4) [:snapshot "drawing_book" "sheets"]))))))))
(deftest custom-equipment-types-are-versioned-and-validated
  (with-database
    (fn [db]
      (let [original (base)
            symbol {"id" "filter-symbol" "kind" "filter" "name" "过滤器示意" "shape" "rect" "color" "#ffffff" "source" "用户资料待审"}
            custom (-> original (assoc "equipment_types" [{"id" "filter" "label" "过滤器"}])
                       (update "symbols" conj symbol) (assoc-in ["mapping" "filter"] "filter-symbol")
                       (assoc-in ["case" "units" 0 "type"] "filter"))
            library (select-keys custom ["equipment_types" "symbols" "mapping"])]
        (is (nil? (contract/validate-snapshot "drawing" original)))
        (is (nil? (contract/validate-snapshot "drawing" custom)))
        (is (nil? (contract/validate-snapshot "library" library)))
        (is (some? (contract/validate-snapshot "drawing" (dissoc custom "equipment_types"))))
        (is (some? (contract/validate-snapshot "drawing" (update custom "mapping" dissoc "filter"))))
        (is (some? (contract/validate-snapshot "drawing" (assoc-in custom ["mapping" "filter"] "t"))))
        (is (some? (contract/validate-snapshot "library" (update library "equipment_types" conj {"id" "FILTER" "label" "重复"}))))
        (is (some? (contract/validate-snapshot "library" (assoc-in library ["equipment_types" 0 "label"] " "))))
        (store/create-asset! db "drawing" "custom-type" "类型测试" original "初始")
        (store/save-version! db "drawing" "custom-type" 1 custom "新增类型")
        (is (= "distillation-column" (get-in (store/get-version db "drawing" "custom-type" 1) [:snapshot "case" "units" 0 "type"])))
        (is (= "filter" (get-in (store/get-version db "drawing" "custom-type" 2) [:snapshot "case" "units" 0 "type"])))
        (is (= "过滤器" (get-in (store/get-version db "drawing" "custom-type" 2) [:snapshot "equipment_types" 0 "label"])))))))

(deftest annotations-are-versioned-and-strictly-validated
  (let [a {"id" "mark-1" "kind" "polyline" "points" [{"x" 10 "y" 20} {"x" 35 "y" 50}]}
        root (-> (snapshot) (assoc "annotations" [a])
                 (assoc-in ["drawing_book" "sheets" 0 "snapshot" "annotations"] [a]))]
    (is (nil? (contract/validate-snapshot "drawing" root)))
    (is (some? (contract/validate-snapshot "drawing" (assoc-in root ["annotations" 0 "points"] [{"x" 1 "y" 2}]))))
    (is (some? (contract/validate-snapshot "drawing" (assoc-in root ["annotations" 0 "kind"] "stream"))))
    (is (some? (contract/validate-snapshot "drawing" (assoc-in root ["drawing_book" "sheets" 0 "snapshot" "annotations"] []))))))

(deftest selected-structure-reports-page-impact-without-modifying-pages
  (let [old (update (get (base) "case") "units" conj {"id" "orphan" "name" "合成设备" "type" "other" "ports" [{"id" "in" "direction" "in"}]})
        incoming (-> old
                     (assoc-in ["units" 0 "type"] "pump")
                     (update "units" (fn [units] (conj (filterv #(not= "orphan" (get % "id")) units)
                                                       {"id" "new-unit" "name" "合成新设备" "type" "other" "ports" [{"id" "in" "direction" "in"}]})))
                     (update "streams" (fn [streams] (filterv #(not= "feed" (get % "id")) streams))))
        plan (reimport-plan/structural-plan old incoming)
        content (-> (base)
                    (assoc "routes" {"stream:feed" [{"x" 1 "y" 2}] "stream:cooled" [{"x" 3 "y" 4}]})
                    (assoc "positions" {"unit:orphan" {"x" 1 "y" 2} "boundary:in:feed" {"x" 2 "y" 3}})
                    (assoc "label_offsets" {"stream:feed" {"distance" 0.5 "offset" 10}})
                    (assoc "pid" {"items" [{"id" "candidate-a" "stream_id" "feed" "status" "confirmed"}
                                           {"id" "candidate-b" "stream_id" "cooled" "status" "rejected"}]}))
        pages [{"sheet" {"id" "s1"} "content" content}
               {"sheet" {"id" "s2"} "content" (update content "mapping" dissoc "other")}]
        selection ["unit:remove:orphan" "unit:add:new-unit" "unit:type:column-01" "stream:remove:feed"]
        impacts (reimport-plan/selected-page-impacts old plan pages selection)
        first-page (first impacts) second-page (second impacts)
        only-type (first (reimport-plan/selected-page-impacts old plan pages ["unit:type:column-01"]))]
    (is (contract/valid-case? incoming))
    (is (= ["feed"] (:old_routes_requiring_review first-page)))
    (is (= ["orphan"] (:removed_unit_positions first-page)))
    (is (= ["boundary:in:feed"] (:removed_stream_boundary_positions first-page)))
    (is (= ["feed"] (:removed_stream_label_offsets first-page)))
    (is (= [{:id "candidate-a" :stream_id "feed" :status "confirmed"}] (:removed_stream_candidates first-page)))
    (is (= 2 (:decisions_needing_review first-page)))
    (is (= [] (:missing_symbol_types first-page)))
    (is (= ["other"] (:missing_symbol_types second-page)))
    (is (empty? (:removed_stream_candidates only-type)))
    (is (empty? (:removed_unit_positions only-type)))
    (is (= content (get-in pages [0 "content"])))
    (is (= :invalid (code-of #(reimport-plan/selected-page-impacts old plan pages ["not-in-plan"]))))))

(deftest reimport-history-check-covers-identities-and-model-scope
  (let [historical {"components" [{"id" "methanol"}]
                    "units" [{"id" "column-01" "ports" [{"id" "feed"}]}]
                    "streams" [{"id" "stream-old"}]}
        operations [{:key "c" :kind "component-add" :component_id "METHANOL"}
                    {:key "u" :kind "unit-add" :unit_id "COLUMN-01"}
                    {:key "p" :kind "port-add" :unit_id "COLUMN-01" :port_id "FEED"}
                    {:key "s" :kind "stream-add" :stream_id "STREAM-OLD"}
                    {:key "no" :kind "unit-add" :unit_id "unique"}]
        rows {3 {"models" {"a" historical}} 2 {"models" {"b" historical}} 1 {"models" {"a" historical}}}]
    (with-redefs [repo/list-versions (fn [_ _] [{:version 3} {:version 2} {:version 1}])
                  repo/find-shared-model-revision (fn [_ args] {:draft_json (json/write-str (get rows (:version args)))})]
      (let [result (store/shared-reimport-historical-identities {:datasource nil} "test" "a" operations nil nil)]
        (is (= ["c" "u" "p" "s"] (mapv :key (:matches result))))
        (is (every? #(= [1 3] (:versions %)) (:matches result)))
        (is (every? #(= 2 (:version_count %)) (:matches result)))
        (is (.contains (:scope result) "其他共享模型"))))))

(deftest reimport-history-preview-survives-restoring-an-older-version
  (with-database
    (fn [db]
      (let [original (snapshot)
            _ (store/create-asset! db "drawing" "history-preview" "测试" original "初始")
            grouping (store/create-model-migration-plan! db "history-preview" 1 {"s1" "a" "s2" "a"})
            _ (store/commit-model-migration! db "history-preview" 1 (:id grouping))
            model (get-in (store/get-shared-model-revision db "history-preview" 2) [:draft "models" "a"])
            added (-> model (assoc "schema_version" "0.2.0") (update "units" conj (test-new-unit)))
            _ (store/add-shared-unit! db "history-preview" 2 "a" added nil "s1")
            _ (store/restore-version! db "drawing" "history-preview" 3 2 "恢复")
            incoming (assoc-in added ["units" 3 "id"] "UNIT-NEW")
            response ((web/handler db) {:request-method :post
                                        :uri "/api/drawings/history-preview/versions/4/shared-models/a/reimport-file-preview"
                                        :headers {"content-type" "application/json"}
                                        :body (io/input-stream (.getBytes (json/write-str incoming) "UTF-8"))})
            data (json/read-str (:body response))]
        (is (= 200 (:status response)))
        (is (= [{"key" "unit:add:UNIT-NEW" "versions" [3] "version_count" 1}]
               (get-in data ["structural_plan" "historical_identity" "matches"])))
        (is (= 4 (:version (store/get-version db "drawing" "history-preview" nil))))))))

(deftest case-diagnostics-are-bounded-and-do-not-imply-full-validity
  (let [old (get (base) "case")
        invalid-stream (assoc-in old ["streams" 0 "mass_fractions"] {"not-in-case" 1.0})
        invalid-unit (assoc-in old ["units" 0 "ports"] [])
        occupied (assoc-in old ["streams" 1 "to"] (get-in old ["streams" 0 "to"]))
        many (assoc old "streams" (mapv (fn [index] (assoc (first (get invalid-stream "streams")) "id" (str "bad-" index))) (range 30)))
        stream-issues (:items (contract/case-validation-diagnostics invalid-stream))
        unit-issues (:items (contract/case-validation-diagnostics invalid-unit))
        occupied-issues (:items (contract/case-validation-diagnostics occupied))
        bounded (contract/case-validation-diagnostics many)]
    (is (nil? (contract/case-validation-diagnostics old)))
    (is (some #(= "/streams[id=feed]" (:path %)) stream-issues))
    (is (some #(= "/units[id=column-01]" (:path %)) unit-issues))
    (is (some #(.contains (:message %) "端口被多条连接占用") occupied-issues))
    (is (= 20 (count (:items bounded))))
    (is (true? (:truncated bounded)))
    (is (> (:total bounded) 20))
    (is (.contains (:note bounded) "部分常见问题"))))

(deftest reimport-object-fields-distinguish-absent-from-null-and-respect-selection
  (let [old (-> (get (base) "case")
                (assoc-in ["units" 0 "tag"] "T-OLD")
                (assoc-in ["units" 0 "field_provenance" "name"] {"origin" "manual" "source_reference" "人工"}))
        incoming (-> old
                     (assoc-in ["components" 0 "name"] "合成新名称")
                     (assoc-in ["components" 0 "cas"] nil)
                     (assoc-in ["units" 0 "name"] "合成新设备名称")
                     (update-in ["units" 0] dissoc "tag")
                     (assoc-in ["streams" 0 "tag"] nil)
                     (assoc-in ["streams" 0 "name"] "合成新物流名称")
                     (update "streams" #(vec (reverse %))))
        plan (reimport-plan/structural-plan old incoming)
        ops (into {} (map (juxt :key identity) (:operations plan)))
        selected ["component:field:methanol:cas" "unit:field:column-01:tag" "stream:field:feed:tag"]
        preview (reimport-plan/preview-selected-structure old incoming selected)
        candidate (:candidate preview)]
    (is (contract/valid-case? incoming))
    (is (= 6 (count ops)))
    (is (= [true false] ((juxt :before_present :after_present) (get ops "unit:field:column-01:tag"))))
    (is (= [false true] ((juxt :before_present :after_present) (get ops "stream:field:feed:tag"))))
    (is (= 4 (:source_index (get ops "stream:field:feed:tag"))))
    (is (true? (:protected (get ops "unit:field:column-01:name"))))
    (is (= "manual" (:previous_origin (get ops "unit:field:column-01:name"))))
    (is (true? (:model_valid preview)))
    (is (nil? (get-in candidate ["components" 0 "cas"])))
    (is (not (contains? (get-in candidate ["units" 0]) "tag")))
    (is (contains? (get-in candidate ["streams" 0]) "tag"))
    (is (nil? (get-in candidate ["streams" 0 "tag"])))
    (is (= (get-in old ["units" 0 "name"]) (get-in candidate ["units" 0 "name"])))
    (is (= "T-OLD" (get-in old ["units" 0 "tag"])))))

(deftest reimport-partial-tag-swap-remains-invalid-until-both-selected
  (let [old (-> (get (base) "case") (assoc-in ["units" 0 "tag"] "A") (assoc-in ["units" 1 "tag"] "B"))
        incoming (-> old (assoc-in ["units" 0 "tag"] "B") (assoc-in ["units" 1 "tag"] "A"))
        first-key "unit:field:column-01:tag" second-key "unit:field:exchanger-01:tag"]
    (is (contract/valid-case? incoming))
    (is (false? (:model_valid (reimport-plan/preview-selected-structure old incoming [first-key]))))
    (is (true? (:model_valid (reimport-plan/preview-selected-structure old incoming [first-key second-key]))))))

(deftest unrepresented-differences-exclude-represented-fields-and-reordered-ids
  (let [old (get (base) "case")
        incoming (-> old (assoc "title" "合成新案例标题")
                     (assoc-in ["units" 0 "name"] "合成新名称")
                     (assoc-in ["simulation" "property_method"] "合成物性方法")
                     (assoc "schema_version" "0.2.0")
                     (assoc-in ["provenance" "review_status"] "reviewed")
                     (update "streams" #(vec (reverse %))))
        plan (reimport-plan/structural-plan old incoming)
        remainder (reimport-plan/unrepresented-differences old incoming plan)
        represented-only (assoc incoming "schema_version" (get old "schema_version") "provenance" (get old "provenance"))
        none (reimport-plan/unrepresented-differences old represented-only (reimport-plan/structural-plan old represented-only))]
    (is (contract/valid-case? incoming))
    (is (= #{"/schema_version" "/provenance/review_status"} (set (map :path (:items remainder)))))
    (is (true? (:any_difference remainder)))
    (is (false? (:truncated remainder)))
    (is (false? (:any_difference none)))
    (is (= "精馏塔" (get-in old ["units" 0 "name"])))))

(deftest reimport-case-and-simulation-fields-are-selected-explicitly
  (let [old (update (get (base) "case") "simulation" dissoc "aspen_version")
        incoming (-> old (assoc "title" "合成新标题")
                     (assoc-in ["simulation" "property_method"] "合成物性法")
                     (assoc-in ["simulation" "aspen_version"] nil))
        plan (reimport-plan/structural-plan old incoming)
        ops (into {} (map (juxt :key identity) (:operations plan)))
        one (reimport-plan/preview-selected-structure old incoming ["case:field:title"])
        all (reimport-plan/preview-selected-structure old incoming (mapv :key (:operations plan)))]
    (is (contract/valid-case? incoming))
    (is (= #{"case:field:title" "simulation:field:property_method" "simulation:field:aspen_version"} (set (keys ops))))
    (is (= "/title" (:source_path (get ops "case:field:title"))))
    (is (= "/simulation/aspen_version" (:source_path (get ops "simulation:field:aspen_version"))))
    (is (= [false true] ((juxt :before_present :after_present) (get ops "simulation:field:aspen_version"))))
    (is (true? (:protected (get ops "case:field:title"))))
    (is (true? (:model_valid one)))
    (is (= (get-in old ["simulation" "property_method"]) (get-in one [:candidate "simulation" "property_method"])))
    (is (true? (:model_valid all)))
    (is (= incoming (:candidate all)))
    (is (false? (:any_difference (reimport-plan/unrepresented-differences old incoming plan))))
    (is (.contains (:note all) "字段来源"))))

(deftest reimport-engineering-semantics-is-selectable-and-traceable
  (let [old (get (base) "case")
        incoming (-> old (assoc-in ["units" 0 "process_role"] "distillation-column")
                     (assoc-in ["units" 0 "ports" 0 "service"] "process")
                     (assoc-in ["units" 0 "ports" 0 "phase"] "liquid")
                     (assoc-in ["units" 0 "ports" 0 "process_role"] "feed-in"))
        plan (reimport-plan/structural-plan old incoming)
        keys ["unit:field:column-01:process_role" "port:field:column-01:feed:phase"
              "port:field:column-01:feed:service" "port:field:column-01:feed:process_role"]
        available (set (map :key (:operations plan)))
        partial (reimport-plan/preview-selected-structure old incoming [(first keys)])
        result (reimport-provenance/preview-provenance old incoming (apply str (repeat 64 "a")) keys)]
    (is (contract/valid-case? incoming))
    (is (every? available keys))
    (is (true? (:model_valid partial)))
    (is (nil? (get-in partial [:candidate "units" 0 "ports" 0 "phase"])))
    (is (true? (:available result)))
    (is (= "distillation-column" (get-in result [:model "units" 0 "process_role"])))
    (is (= "liquid" (get-in result [:model "units" 0 "ports" 0 "phase"])))
    (is (= "imported" (get-in result [:model "units" 0 "ports" 0 "field_provenance" "phase" "origin"])))
    (is (.contains (get-in result [:model "units" 0 "ports" 0 "field_provenance" "phase" "source_reference"]) "/units/0/ports/0/phase"))
    (is (nil? (get-in old ["units" 0 "process_role"])))))

(deftest reimport-candidate-scheme-is-selectable-and-traceable
  (let [old (get (base) "case")
        scheme (get (json/read-str (slurp "fixtures/project/t101-continuous.json")) "candidate_scheme")
        incoming (assoc old "candidate_scheme" scheme)
        key "case:field:candidate_scheme"
        plan (reimport-plan/structural-plan old incoming)
        chosen (reimport-plan/preview-selected-structure old incoming [key])
        result (reimport-provenance/preview-provenance old incoming (apply str (repeat 64 "a")) [key])]
    (is (contract/valid-case? incoming))
    (is (some #(= key (:key %)) (:operations plan)))
    (is (true? (:model_valid chosen)))
    (is (true? (:available result)))
    (is (= scheme (get-in result [:model "candidate_scheme"])))
    (is (= "imported" (get-in result [:model "field_provenance" "candidate_scheme" "origin"])))
    (is (.contains (get-in result [:model "field_provenance" "candidate_scheme" "source_reference"]) "/candidate_scheme"))
    (is (nil? (get old "candidate_scheme")))))

(deftest reimport-port-geometry-is-selectable-and-reports-old-routes
  (let [old (-> (get (base) "case") (assoc "schema_version" "0.2.0")
                (assoc-in ["units" 0 "ports" 0 "side"] "right")
                (assoc-in ["units" 0 "ports" 0 "field_provenance" "side"] {"origin" "manual" "source_reference" "人工"}))
        incoming (-> old (assoc-in ["units" 0 "ports" 0 "side"] "left")
                     (assoc-in ["units" 0 "ports" 0 "offset"] 0.4)
                     (assoc-in ["units" 0 "ports" 0 "symbol_binding"] {"symbol_id" "t" "port_id" "anchor"})
                     (update-in ["units" 0 "ports"] #(vec (reverse %))))
        plan (reimport-plan/structural-plan old incoming)
        ops (into {} (map (juxt :key identity) (:operations plan)))
        key "port:field:column-01:feed:side"
        partial (reimport-plan/preview-selected-structure old incoming [key])
        all (reimport-plan/preview-selected-structure old incoming (mapv :key (:operations plan)))
        pages [{"sheet" {"id" "s1"} "content" (assoc (base) "routes" {"stream:feed" [{"x" 1 "y" 2}]})}]
        impacts (reimport-plan/selected-page-impacts old plan pages [key])]
    (is (contract/valid-case? incoming))
    (is (= 3 (count ops)))
    (is (= "/units/0/ports/2/side" (:source_path (get ops key))))
    (is (true? (:protected (get ops key))))
    (is (= "manual" (:previous_origin (get ops key))))
    (is (true? (:model_valid partial)))
    (is (= "left" (get-in partial [:candidate "units" 0 "ports" 0 "side"])))
    (is (not (contains? (get-in partial [:candidate "units" 0 "ports" 0]) "offset")))
    (is (= ["feed"] (:old_routes_requiring_review (first impacts))))
    (is (true? (:model_valid all)))
    (is (false? (:any_difference (reimport-plan/unrepresented-differences old incoming plan))))
    (is (= "right" (get-in old ["units" 0 "ports" 0 "side"])))
    (is (.contains (:note all) "图例"))))

(deftest page-binding-check-detects-different-legend-definitions
  (let [model (-> (get (base) "case")
                  (assoc-in ["units" 0 "ports" 0 "side"] "top")
                  (assoc-in ["units" 0 "ports" 0 "offset"] 0.4)
                  (assoc-in ["units" 0 "ports" 0 "symbol_binding"] {"symbol_id" "t" "port_id" "anchor"}))
        good (assoc-in (base) ["symbols" 0 "catalog" "port_definitions"]
                       [{"id" "anchor" "direction" "in" "side" "top" "offset" 0.4}])
        page (fn [content] {"sheet" {"id" "test"} "content" content})
        valid (reimport-plan/page-binding-check model (page good))
        moved (reimport-plan/page-binding-check (assoc-in model ["units" 0 "ports" 0 "side"] "left") (page good))
        other-symbol (reimport-plan/page-binding-check model (page (assoc-in good ["mapping" "distillation-column"] "h")))
        other-offset (reimport-plan/page-binding-check model (page (assoc-in good ["symbols" 0 "catalog" "port_definitions" 0 "offset"] 0.5)))
        no-anchor (reimport-plan/page-binding-check model (page (update-in good ["symbols" 0 "catalog"] dissoc "port_definitions")))]
    (is (:checked valid))
    (is (= 0 (:total valid)))
    (is (= [{:unit_id "column-01" :port_id "feed" :reason "端口方位与图例锚点不同"}] (:conflicts moved)))
    (is (= "设备类型未配置有效图例" (get-in other-symbol [:conflicts 0 :reason])))
    (is (= "端口偏移与图例锚点不同" (get-in other-offset [:conflicts 0 :reason])))
    (is (= "图例中不存在绑定锚点" (get-in no-anchor [:conflicts 0 :reason])))
    (is (nil? (reimport-plan/page-binding-check nil (page good))))))

(deftest shared-pages-preserve-independent-device-symbols
  (let [extra [{"id" "h2" "kind" "heat-exchanger" "name" "图例2" "shape" "ellipse" "color" "#ffffff" "source" "测试"}
               {"id" "h3" "kind" "heat-exchanger" "name" "图例3" "shape" "rect" "color" "#ffffff" "source" "测试"}]
        content (update (base) "symbols" into extra)
        page-a (assoc-in content ["case" "drawing_rules" "unit_symbols" "exchanger-01"]
                         {"symbol_id" "h2" "source_reference" "图页1"})
        page-b (assoc-in content ["case" "drawing_rules" "unit_symbols" "exchanger-01"]
                         {"symbol_id" "h3" "source_reference" "图页2"})
        original (assoc page-a "drawing_book" {"schema_version" "1.0.0" "active_id" "s1"
                                                "project" {"company" "" "project_name" "测试" "project_number" "" "client" "" "discipline" ""}
                                                "sheets" [(sheet "s1" "pfd" page-a) (sheet "s2" "pid" page-b)]})
        draft (shared-model/build-draft original {"s1" "m" "s2" "m"})
        restored (shared-model/restore-snapshot draft)]
    (is (= original restored))
    (is (= "h2" (get-in restored ["drawing_book" "sheets" 0 "snapshot" "case" "drawing_rules" "unit_symbols" "exchanger-01" "symbol_id"])))
    (is (= "h3" (get-in restored ["drawing_book" "sheets" 1 "snapshot" "case" "drawing_rules" "unit_symbols" "exchanger-01" "symbol_id"])))
    (with-database
      (fn [db]
        (store/create-asset! db "drawing" "independent-symbols" "测试" original "初始")
        (let [plan (store/create-model-migration-plan! db "independent-symbols" 1 {"s1" "m" "s2" "m"})
              result (store/commit-model-migration! db "independent-symbols" 1 (:id plan))]
          (is (= original (:snapshot result)))
          (is (= "h2" (get-in (store/get-version db "drawing" "independent-symbols" 2)
                               [:snapshot "drawing_book" "sheets" 0 "snapshot" "case" "drawing_rules" "unit_symbols" "exchanger-01" "symbol_id"])))
          (is (= "h3" (get-in (store/get-version db "drawing" "independent-symbols" 2)
                               [:snapshot "drawing_book" "sheets" 1 "snapshot" "case" "drawing_rules" "unit_symbols" "exchanger-01" "symbol_id"]))))))))

(deftest reimport-checks-page-specific-symbol-bindings
  (let [content (base) model (get content "case")
        binding {"symbol_id" "t" "source_reference" "客户图例"}
        page {"content" content "case_local" {"drawing_rules" {"unit_symbols" {"column-01" binding}}}}
        removed (update model "units" #(vec (remove (fn [unit] (= "column-01" (get unit "id"))) %)))
        changed (assoc-in model ["units" 0 "type"] "pump")]
    (is (= 0 (:total (reimport-plan/page-binding-check model page))))
    (is (= "本页专属图例绑定的设备已删除" (get-in (reimport-plan/page-binding-check removed page) [:conflicts 0 :reason])))
    (is (= "本页专属图例与设备类型不匹配" (get-in (reimport-plan/page-binding-check changed page) [:conflicts 0 :reason])))))

(deftest reimport-operation-pages-preserve-cross-page-selection-and-history
  (with-database
    (fn [db]
      (let [original (snapshot)
            _ (store/create-asset! db "drawing" "paged-ops" "测试" original "初始")
            grouping (store/create-model-migration-plan! db "paged-ops" 1 {"s1" "a" "s2" "a"})
            _ (store/commit-model-migration! db "paged-ops" 1 (:id grouping))
            model (get-in (store/get-shared-model-revision db "paged-ops" 2) [:draft "models" "a"])
            seed (-> model (assoc "schema_version" "0.2.0")
                     (update "units" conj (assoc (test-new-unit) "id" "new-00")))
            _ (store/add-shared-unit! db "paged-ops" 2 "a" seed nil "s1")
            _ (store/restore-version! db "drawing" "paged-ops" 3 2 "恢复")
            added (mapv (fn [index] {"id" (format "new-%02d" index) "name" "合成设备" "type" "other"
                                     "ports" [{"id" "in" "direction" "in"}]}) (range 25))
            incoming (update model "units" into added)
            bytes (.getBytes (json/write-str incoming) "UTF-8")
            handler (web/handler db)
            post (fn [headers body] (handler {:request-method :post
                                              :uri "/api/drawings/paged-ops/versions/4/shared-models/a/reimport-file-preview"
                                              :headers (merge {"content-type" "application/json"} headers)
                                              :body (io/input-stream body)}))
            first-response (post {} bytes) first-data (json/read-str (:body first-response))
            sha (get first-data "file_sha256")
            second-response (post {"x-source-sha256" sha "x-operation-offset" "20"
                                   "x-structural-selection" "unit:add:new-00,unit:add:new-24"} bytes)
            second-data (json/read-str (:body second-response))
            keys-1 (mapv #(get % "key") (get-in first-data ["structural_plan" "items"]))
            keys-2 (mapv #(get % "key") (get-in second-data ["structural_plan" "items"]))
            excessive (clojure.string/join "," (take 21 (concat keys-1 keys-2)))]
        (is (contract/valid-case? incoming))
        (is (= 200 (:status first-response) (:status second-response)))
        (is (= [20 5] [(count keys-1) (count keys-2)]))
        (is (= 25 (count (set (concat keys-1 keys-2)))))
        (is (= [20 nil] [(get-in first-data ["structural_plan" "next_offset"]) (get-in second-data ["structural_plan" "next_offset"])]))
        (is (true? (get-in second-data ["selection_check" "model_valid"])))
        (is (= [{"key" "unit:add:new-00" "versions" [3] "version_count" 1}]
               (get-in second-data ["structural_plan" "historical_identity" "matches"])))
        (is (= 409 (:status (post {"x-operation-offset" "20"} bytes))))
        (is (= 409 (:status (post {"x-source-sha256" (apply str (repeat 64 "0")) "x-operation-offset" "20"} bytes))))
        (is (= 422 (:status (post {"x-source-sha256" sha "x-structural-selection" excessive} bytes))))
        (is (= 422 (:status (post {"x-source-sha256" sha "x-operation-offset" "-1"} bytes))))
        (is (= 4 (:version (store/get-version db "drawing" "paged-ops" nil))))))))

(deftest reimport-selection-prefix-binds-exact-source-bytes-and-rejects-malformed-data
  (with-database
    (fn [db]
      (let [original (snapshot)
            _ (store/create-asset! db "drawing" "selection-prefix" "测试" original "初始")
            grouping (store/create-model-migration-plan! db "selection-prefix" 1 {"s1" "a" "s2" "a"})
            _ (store/commit-model-migration! db "selection-prefix" 1 (:id grouping))
            model (get-in (store/get-shared-model-revision db "selection-prefix" 2) [:draft "models" "a"])
            added (mapv (fn [index] {"id" (format "new-%02d" index) "name" "合成设备" "type" "other"
                                     "ports" [{"id" "in" "direction" "in"}]}) (range 25))
            incoming (update model "units" into added)
            source (.getBytes (json/write-str incoming) "UTF-8")
            handler (web/handler db)
            post (fn [headers body] (handler {:request-method :post
                                              :uri "/api/drawings/selection-prefix/versions/2/shared-models/a/reimport-file-preview"
                                              :headers (merge {"content-type" "application/json"} headers)
                                              :body (io/input-stream body)}))
            initial (json/read-str (:body (post {} source))) sha (get initial "file_sha256")
            chosen (mapv #(format "unit:add:new-%02d" %) (range 25))
            prefix (.getBytes (json/write-str chosen) "UTF-8")
            combined (byte-array (concat prefix source))
            headers {"x-source-sha256" sha "x-selection-byte-length" (str (alength prefix))}
            response (post headers combined) data (json/read-str (:body response))
            malformed (.getBytes "[] true" "UTF-8")
            bad-utf8 (byte-array [(unchecked-byte 0xc3) (unchecked-byte 0x28)])
            too-many (.getBytes (json/write-str (vec (repeat 20001 "x"))) "UTF-8")]
        (is (= 200 (:status response)))
        (is (= 200 (:status (post (assoc headers "content-type" "application/octet-stream") combined))))
        (is (= 422 (:status (post {"content-type" "application/octet-stream"} source))))
        (is (= 422 (:status (post (assoc headers "content-type" "application/octet-stream" "host" "example.test" "origin" "https://elsewhere.test") combined))))
        (is (= sha (get data "file_sha256")))
        (is (= (alength source) (get data "file_size_bytes")))
        (is (true? (get-in data ["selection_check" "model_valid"])))
        (is (= 25 (get-in data ["audit_preview" "total"])))
        (is (true? (get-in data ["audit_preview" "truncated"])))
        (let [page2 (json/read-str (:body (post (assoc headers "x-audit-offset" "20") combined)))
              first-page (get-in data ["audit_preview" "items"]) second-page (get-in page2 ["audit_preview" "items"])]
          (is (= 20 (get-in data ["audit_preview" "next_offset"])))
          (is (= 20 (get-in page2 ["audit_preview" "offset"])))
          (is (nil? (get-in page2 ["audit_preview" "next_offset"])))
          (is (= 5 (count second-page)))
          (is (= (set chosen) (set (map #(get % "key") (concat first-page second-page)))))
          (is (every? #(and (true? (get % "after_present")) (string? (get % "after_json"))) second-page)))
        (is (= 409 (:status (post {"x-audit-offset" "20"} source))))
        (is (= 422 (:status (post (assoc headers "x-audit-offset" "-1") combined))))
        (is (empty? (get-in data ["selection_check" "missing"])))
        (is (= 409 (:status (post {"x-selection-byte-length" (str (alength prefix))} combined))))
        (is (= 422 (:status (post (assoc headers "x-structural-selection" "x") combined))))
        (is (= 422 (:status (post (assoc headers "x-selection-byte-length" "0") combined))))
        (is (= 422 (:status (post (assoc headers "x-selection-byte-length" "99999999") combined))))
        (is (= 422 (:status (post (assoc headers "x-selection-byte-length" (str (alength malformed))) (byte-array (concat malformed source))))))
        (is (= 422 (:status (post (assoc headers "x-selection-byte-length" "2") (byte-array (concat bad-utf8 source))))))
        (is (= 422 (:status (post (assoc headers "x-selection-byte-length" (str (alength too-many))) (byte-array (concat too-many source))))))
        (is (= 409 (:status (post headers (byte-array (concat prefix (.getBytes (str (json/write-str incoming) " ") "UTF-8")))))))
        (is (= 413 (:status (post headers (byte-array (concat prefix (byte-array (inc (* 2 1024 1024)))))))))
        (is (= 2 (:version (store/get-version db "drawing" "selection-prefix" nil))))))))

(deftest reimport-book-preview-resets-affected-routes-and-protects-other-models
  (let [content (-> (base) (assoc "routes" {"stream:feed" [{"x" 1 "y" 2}] "stream:cooled" [{"x" 3 "y" 4}]})
                    (assoc "positions" {"boundary:in:feed" {"x" 4 "y" 5}}))
        pid-data (-> (pid/proposals {:version 1 :snapshot content})
                     (assoc-in ["items" 0 "status"] "confirmed") (assoc-in ["items" 0 "reviewer"] "测试"))
        original (assoc content "drawing_book" {"schema_version" "1.0.0" "active_id" "s1"
                                                "project" {"company" "" "project_name" "" "project_number" "" "client" "" "discipline" ""}
                                                "sheets" [(sheet "s1" "pfd" content) (sheet "s2" "pid" (assoc content "pid" pid-data))]})
        draft (shared-model/build-draft original {"s1" "a" "s2" "a"})
        separate (shared-model/build-draft original {"s1" "a" "s2" "b"})
        old (get-in draft ["models" "a"]) feed (first (get old "streams"))
        added {"id" "mix-new" "name" "合成设备" "type" "other" "ports" [{"id" "in" "direction" "in"} {"id" "out" "direction" "out"}]}
        bridge (assoc feed "id" "bridge" "name" "合成物流" "from" {"unit_id" "mix-new" "port_id" "out"})
        incoming (-> old (update "units" conj added) (assoc-in ["streams" 0 "to"] {"unit_id" "mix-new" "port_id" "in"}) (update "streams" conj bridge))
        selected ["unit:add:mix-new" "stream:add:bridge" "stream:endpoint:feed:to"]
        preview (reimport-draft/preview-book draft "a" incoming selected (apply str (repeat 64 "a")))
        separate-preview (reimport-draft/preview-book separate "a" incoming selected (apply str (repeat 64 "a")))
        after (shared-model/restore-snapshot (:draft preview))
        separate-after (shared-model/restore-snapshot (:draft separate-preview))]
    (is (:available preview))
    (is (true? (:provenance_prepared preview)))
    (is (= "imported" (get-in after ["case" "streams" 0 "field_provenance" "to" "origin"])))
    (is (.contains (get-in after ["case" "streams" 0 "field_provenance" "to" "source_reference"]) "/streams/0/to"))
    (is (nil? (get-in after ["routes" "stream:feed"])))
    (is (nil? (get-in after ["drawing_book" "sheets" 1 "snapshot" "routes" "stream:feed"])))
    (is (= [{"x" 3 "y" 4}] (get-in after ["routes" "stream:cooled"])))
    (is (= {"x" 4 "y" 5} (get-in after ["positions" "boundary:in:feed"])))
    (is (= "needs-review" (get-in after ["drawing_book" "sheets" 1 "snapshot" "pid" "items" 0 "status"])))
    (is (= "confirmed" (get-in original ["drawing_book" "sheets" 1 "snapshot" "pid" "items" 0 "status"])))
    (is (= original (shared-model/restore-snapshot draft)))
    (is (:available separate-preview))
    (is (= (get-in original ["drawing_book" "sheets" 1]) (get-in separate-after ["drawing_book" "sheets" 1])))
    (is (false? (:available (reimport-draft/preview-book draft "a" incoming ["stream:endpoint:feed:to"] (apply str (repeat 64 "a"))))))))

(deftest reimport-book-preview-blocks-removing-candidate-references-and-cleans-orphans
  (let [content (-> (base) (assoc "routes" {"stream:feed" [{"x" 1 "y" 2}]})
                    (assoc "positions" {"boundary:in:feed" {"x" 4 "y" 5}})
                    (assoc "label_offsets" {"stream:feed" {"distance" 0.5 "offset" 10}}))
        pid-data (pid/proposals {:version 1 :snapshot content})
        make-book (fn [pid] (assoc content "drawing_book" {"schema_version" "1.0.0" "active_id" "s1"
                                                           "project" {"company" "" "project_name" "" "project_number" "" "client" "" "discipline" ""}
                                                           "sheets" [(sheet "s1" "pfd" content) (sheet "s2" "pid" (assoc content "pid" pid))]}))
        blocked-draft (shared-model/build-draft (make-book pid-data) {"s1" "a" "s2" "a"})
        clear-draft (shared-model/build-draft (make-book nil) {"s1" "a" "s2" "a"})
        old (get-in clear-draft ["models" "a"])
        incoming (update old "streams" (fn [streams] (filterv #(not= "feed" (get % "id")) streams)))
        blocked (reimport-draft/preview-book blocked-draft "a" incoming ["stream:remove:feed"] (apply str (repeat 64 "a")))
        clear (reimport-draft/preview-book clear-draft "a" incoming ["stream:remove:feed"] (apply str (repeat 64 "a")))
        after (shared-model/restore-snapshot (:draft clear))]
    (is (false? (:available blocked)))
    (is (some #(.contains (:message %) "候选引用") (:blockers blocked)))
    (is (nil? (:draft blocked)))
    (is (:available clear))
    (is (nil? (get-in after ["positions" "boundary:in:feed"])))
    (is (nil? (get-in after ["routes" "stream:feed"])))
    (is (nil? (get-in after ["label_offsets" "stream:feed"])))
    (is (= 4 (count (get-in after ["case" "streams"]))))))

(deftest reimport-audit-preview-preserves-presence-and-source-indices
  (let [old (get (base) "case")
        incoming (-> old (assoc-in ["components" 0 "cas"] nil)
                     (assoc-in ["units" 0 "tag"] nil)
                     (assoc-in ["units" 0 "ports" 0 "side"] "left")
                     (assoc-in ["streams" 3 "temperature_k"] 320)
                     (update "streams" (fn [items] (vec (reverse (filter #(not= "feed" (get % "id")) items)))))
                     (update "units" #(vec (reverse %))))
        structure (reimport-plan/structural-plan old incoming)
        selected ["component:field:methanol:cas" "unit:field:column-01:tag" "port:field:column-01:feed:side"
                  "stream:field:cooled:temperature_k" "stream:remove:feed"]
        sha (apply str (repeat 64 "a"))
        audit (reimport-audit/preview-audit old incoming sha selected)
        changes (into {} (map (juxt :key identity) (:changes audit)))]
    (is (contract/valid-case? incoming))
    (is (= 5 (:selected_count audit)))
    (is (= sha (:source_sha256 audit)))
    (is (= [false nil true "null"] ((juxt :before_present :before_json :after_present :after_json) (get changes "unit:field:column-01:tag"))))
    (is (= [true "\"67-56-1\"" true "null"] ((juxt :before_present :before_json :after_present :after_json) (get changes "component:field:methanol:cas"))))
    (is (= "/units/2/tag" (:source_path (get changes "unit:field:column-01:tag"))))
    (is (= "/units/2/ports/0/side" (:source_path (get changes "port:field:column-01:feed:side"))))
    (is (= "/streams/1/temperature_k" (:source_path (get changes "stream:field:cooled:temperature_k"))))
    (is (nil? (:source_path (get changes "stream:remove:feed"))))
    (is (false? (:source_present (get changes "stream:remove:feed"))))
    (is (= "feed" (get-in changes ["stream:remove:feed" :identity :stream_id])))
    (is (= :invalid (code-of #(reimport-audit/preview-audit old incoming "not-a-hash" selected))))
    (is (= :invalid (code-of #(reimport-audit/preview-audit old incoming sha ["unknown"]))))
    (is (= 5 (count (get old "streams"))))
    (is (.contains (:note audit) "未保存"))))

(deftest reimport-evidence-and-version-share-transaction-and-preserve-bytes
  (with-database
    (fn [db]
      (let [original (snapshot) id "reimport-evidence" time "2026-11-23T00:00:00Z"
            _ (store/create-asset! db "drawing" id "测试" original "初始")
            old (get original "case") incoming (assoc-in old ["streams" 0 "tag"] nil)
            source (.getBytes (json/write-str incoming) "UTF-8")
            digest (.digest (java.security.MessageDigest/getInstance "SHA-256") source)
            sha (apply str (map (fn [byte] (format "%02x" (bit-and 255 byte))) digest))
            selection ["stream:field:feed:tag"] audit (reimport-audit/preview-audit old incoming sha selection)
            persist (deref (resolve 'aspen-to-pid.store/persist-reimport-evidence!))
            insert-version (fn [tx]
                             (repo/advance-asset! tx {:kind "drawing" :id id :expected_version 1 :updated_at time})
                             (repo/insert-version! tx {:kind "drawing" :id id :version 2 :parent_version 1 :restored_from nil
                                                       :message "测试" :snapshot_json (json/write-str original) :created_at time}))]
        (try (jdbc/with-transaction [tx (:datasource db)]
               (insert-version tx)
               (persist tx id 2 1 "a" source selection audit nil time)
               (throw (ex-info "模拟回滚" {})))
             (catch clojure.lang.ExceptionInfo _ nil))
        (is (= 1 (:version (store/get-version db "drawing" id nil))))
        (is (= :not-found (code-of #(store/get-reimport-evidence db id 2))))
        (is (= :invalid (code-of #(jdbc/with-transaction [tx (:datasource db)]
                                    (persist tx id 2 1 "a" source selection (assoc audit :source_sha256 (apply str (repeat 64 "0"))) nil time)))))
        (jdbc/with-transaction [tx (:datasource db)]
          (insert-version tx)
          (persist tx id 2 1 "a" source selection audit nil time))
        (let [saved (store/get-reimport-evidence db id 2)]
          (is (= sha (:source_sha256 saved)))
          (is (nil? (:exclusions saved)))
          (is (= (alength source) (:source_size_bytes saved)))
          (is (java.util.Arrays/equals ^bytes source ^bytes (:source_bytes saved)))
          (is (= selection (:selection saved)))
          (is (= [false true "null"] ((juxt #(get % "before_present") #(get % "after_present") #(get % "after_json")) (first (:changes saved)))))
          (aset-byte ^bytes (:source_bytes saved) 0 (byte 0))
          (is (java.util.Arrays/equals ^bytes source ^bytes (:source_bytes (store/get-reimport-evidence db id 2)))))
        (jdbc/execute! (:datasource db) ["UPDATE reimport_evidence SET source_bytes = ? WHERE drawing_id = ? AND version = ?" (.getBytes "坏数据" "UTF-8") id 2])
        (is (= :invalid (code-of #(store/get-reimport-evidence db id 2))))))))

(deftest reimport-provenance-preserves-first-origin-and-absent-fields
  (let [old (-> (get (base) "case") (assoc "schema_version" "0.2.0")
                (assoc-in ["streams" 0 "temperature_k"] 300)
                (assoc-in ["streams" 0 "field_provenance" "temperature_k"]
                          {"origin" "manual" "source_reference" "人工修改" "original_json" "280"
                           "original_origin" "synthetic" "original_source_reference" "合成初值"}))
        incoming (-> old (assoc-in ["streams" 0 "temperature_k"] 310)
                     (assoc-in ["streams" 0 "tag"] nil) (assoc-in ["units" 0 "name"] "合成新设备")
                     (update "streams" #(vec (reverse %))))
        sha (apply str (repeat 64 "a"))
        selected ["unit:field:column-01:name" "stream:field:feed:tag" "stream:field:feed:temperature_k"]
        preview (reimport-provenance/preview-provenance old incoming sha selected)
        model (:model preview) feed (first (filter #(= "feed" (get % "id")) (get model "streams")))
        metadata (get-in feed ["field_provenance" "temperature_k"])
        next-source (assoc-in model ["streams" 0 "temperature_k"] 315)
        second (reimport-provenance/preview-provenance model next-source (apply str (repeat 64 "b")) ["stream:field:feed:temperature_k"])]
    (is (:available preview))
    (is (contract/valid-case? model))
    (is (= "imported" (get metadata "origin")))
    (is (= "280" (get metadata "original_json")))
    (is (= "synthetic" (get metadata "original_origin")))
    (is (= "合成初值" (get metadata "original_source_reference")))
    (is (.contains (get metadata "source_reference") "/streams/4/temperature_k"))
    (is (not (contains? (get-in feed ["field_provenance" "tag"]) "original_json")))
    (is (= [false true "null"] ((juxt :before_present :after_present :after_json)
                                (first (filter #(= "stream:field:feed:tag" (:key %)) (get-in preview [:audit :changes]))))))
    (is (= "精馏塔" (json/read-str (get-in model ["units" 0 "field_provenance" "name" "original_json"]))))
    (is (= "280" (get-in second [:model "streams" 0 "field_provenance" "temperature_k" "original_json"])))
    (is (= 300 (get-in old ["streams" 0 "temperature_k"])))
    (is (.contains (:note preview) "尚未保存"))))

(deftest reimport-provenance-relabels-new-object-claims-and-traces-endpoints
  (let [old (get (base) "case") feed (first (get old "streams"))
        added {"id" "mix-new" "name" "合成设备" "type" "other"
               "field_provenance" {"name" {"origin" "aspen-export" "source_reference" "未验证声明"}}
               "ports" [{"id" "in" "direction" "in" "side" "left"} {"id" "out" "direction" "out" "side" "right"}]}
        bridge (assoc feed "id" "bridge" "name" "合成物流" "from" {"unit_id" "mix-new" "port_id" "out"})
        incoming (-> old (update "units" conj added) (assoc-in ["streams" 0 "to"] {"unit_id" "mix-new" "port_id" "in"}) (update "streams" conj bridge))
        selected ["unit:add:mix-new" "stream:add:bridge" "stream:endpoint:feed:to"]
        preview (reimport-provenance/preview-provenance old incoming (apply str (repeat 64 "c")) selected)
        model (:model preview)]
    (is (:available preview))
    (is (contract/valid-case? model))
    (is (= "imported" (get-in model ["units" 3 "field_provenance" "name" "origin"])))
    (is (.contains (get-in model ["units" 3 "ports" 0 "field_provenance" "side" "source_reference"]) "/units/3/ports/0/side"))
    (is (.contains (get-in model ["streams" 5 "field_provenance" "from" "source_reference"]) "/streams/5/from"))
    (is (= {"unit_id" "column-01" "port_id" "feed"}
           (json/read-str (get-in model ["streams" 0 "field_provenance" "to" "original_json"]))))
    (is (= "aspen-export" (get-in incoming ["units" 3 "field_provenance" "name" "origin"])))
    (is (false? (:available (reimport-provenance/preview-provenance old incoming (apply str (repeat 64 "c")) ["stream:endpoint:feed:to"]))))))

(deftest reimport-provenance-retains-large-original-in-audit-without-truncation
  (let [base-model (get (base) "case")
        components (mapv (fn [i] {"id" (format "component-%03d-long-identifier" i) "name" "合成组分" "cas" nil}) (range 200))
        fractions (into {} (map (fn [item] [(get item "id") 0.005]) components))
        old (-> base-model (assoc "components" components) (assoc-in ["provenance" "origin"] "manual")
                (assoc-in ["simulation" "run_status"] "unknown")
                (update "streams" (fn [streams] (mapv #(assoc % "mass_fractions" fractions) streams))))
        incoming (-> old (assoc-in ["streams" 0 "mass_fractions" (get-in components [0 "id"])] 0.006)
                     (assoc-in ["streams" 0 "mass_fractions" (get-in components [1 "id"])] 0.004))
        preview (reimport-provenance/preview-provenance old incoming (apply str (repeat 64 "d")) ["stream:field:feed:mass_fractions"])
        change (first (get-in preview [:audit :changes]))]
    (is (contract/valid-case? old))
    (is (contract/valid-case? incoming))
    (is (:available preview))
    (is (= 1 (:large_original_count preview)))
    (is (> (count (:before_json change)) 2000))
    (is (not (contains? (get-in preview [:model "streams" 0 "field_provenance" "mass_fractions"]) "original_json")))
    (is (= fractions (json/read-str (:before_json change))))))

(deftest reimport-history-check-includes-pre-migration-same-case-pages
  (with-database
    (fn [db]
      (let [content (-> (base) (assoc-in ["case" "schema_version"] "0.2.0")
                        (update-in ["case" "units"] conj (test-new-unit)))
            make-book (fn [page] (assoc page "drawing_book" {"schema_version" "1.0.0" "active_id" "s1"
                                                               "project" {"company" "" "project_name" "" "project_number" "" "client" "" "discipline" ""}
                                                               "sheets" [(sheet "s1" "pfd" page) (sheet "s2" "pid" page)]}))
            v1 (make-book content)
            v2 (make-book (-> content
                              (update-in ["case" "units"] (fn [units] (filterv #(not= "unit-new" (get % "id")) units)))
                              (assoc-in ["case" "provenance" "origin"] "manual")
                              (assoc-in ["case" "simulation" "run_status"] "unknown")))
            _ (store/create-asset! db "drawing" "legacy-id" "测试" v1 "初始")
            _ (store/save-version! db "drawing" "legacy-id" 1 v2 "删除旧设备")
            grouping (store/create-model-migration-plan! db "legacy-id" 2 {"s1" "a" "s2" "a"})
            _ (store/commit-model-migration! db "legacy-id" 2 (:id grouping))
            old (get-in (store/get-shared-model-revision db "legacy-id" 3) [:draft "models" "a"])
            incoming (update old "units" conj (assoc (test-new-unit) "id" "UNIT-NEW"))
            ops (:operations (reimport-plan/structural-plan old incoming))
            result (store/shared-reimport-historical-identities db "legacy-id" "a" ops (get old "case_id") (get-in old ["provenance" "origin"]))]
        (is (= [{:key "unit:add:UNIT-NEW" :versions [1] :version_count 1}] (:matches result)))
        (is (= :invalid (code-of #(store/prepare-shared-unit-addition db "legacy-id" 3 "a" incoming nil "s1"))))
        (is (= :invalid (code-of #(store/add-shared-unit! db "legacy-id" 3 "a" incoming nil "s1"))))
        (let [bytes (.getBytes (json/write-str incoming) "UTF-8")
              digest (.digest (java.security.MessageDigest/getInstance "SHA-256") bytes)
              sha (apply str (map (fn [byte] (format "%02x" (bit-and 255 byte))) digest))]
          (is (= :invalid (code-of #(store/commit-reimport! db "legacy-id" 3 "a" bytes ["unit:add:UNIT-NEW"] sha))))
          (is (= :not-found (code-of #(store/get-reimport-evidence db "legacy-id" 4)))))
        (is (.contains (:scope result) "同案例"))
        (is (= 3 (:version (store/get-version db "drawing" "legacy-id" nil))))))))

(deftest manual-shared-port-and-stream-reject-pre-migration-identities
  (with-database
    (fn [db]
      (let [content (-> (base) (assoc-in ["case" "schema_version"] "0.2.0")
                        (update-in ["case" "units"] conj (test-new-unit))
                        (update-in ["case" "units" 0 "ports"] conj (test-new-port))
                        (update-in ["case" "streams"] conj (test-new-stream)))
            make-book (fn [page] (assoc page "drawing_book" {"schema_version" "1.0.0" "active_id" "s1"
                                                               "project" {"company" "" "project_name" "" "project_number" "" "client" "" "discipline" ""}
                                                               "sheets" [(sheet "s1" "pfd" page) (sheet "s2" "pid" page)]}))
            v1 (make-book content)
            v2 (make-book (-> content (update-in ["case" "units" 0 "ports"] pop)
                              (update-in ["case" "streams"] pop)
                              (assoc-in ["case" "provenance" "origin"] "manual")
                              (assoc-in ["case" "simulation" "run_status"] "unknown")))
            _ (store/create-asset! db "drawing" "legacy-manual" "旧身份" v1 "初始")
            _ (store/save-version! db "drawing" "legacy-manual" 1 v2 "删除旧对象")
            grouping (store/create-model-migration-plan! db "legacy-manual" 2 {"s1" "a" "s2" "a"})
            _ (store/commit-model-migration! db "legacy-manual" 2 (:id grouping))
            model (get-in (store/get-shared-model-revision db "legacy-manual" 3) [:draft "models" "a"])
            with-port (update-in model ["units" 0 "ports"] conj (assoc (test-new-port) "id" "SPARE"))
            with-stream (update model "streams" conj (assoc (test-new-stream) "id" "STREAM-NEW"))]
        (is (= :invalid (code-of #(store/prepare-shared-port-change db "legacy-manual" 3 "a" with-port nil "s1" "add"))))
        (is (= :invalid (code-of #(store/change-shared-port! db "legacy-manual" 3 "a" with-port nil "s1" "add"))))
        (is (= :invalid (code-of #(store/prepare-shared-stream-change db "legacy-manual" 3 "a" with-stream nil "s1" "add"))))
        (is (= :invalid (code-of #(store/change-shared-stream! db "legacy-manual" 3 "a" with-stream nil "s1" "add"))))
        (is (= [3 2 1] (mapv :version (store/list-versions db "drawing" "legacy-manual"))))))))

(defn- synthetic-reimport-setup [db id]
  (let [content (assoc (base) "routes" {"stream:feed" [{"x" 1 "y" 2}] "stream:cooled" [{"x" 3 "y" 4}]})
        pid-data (-> (pid/proposals {:version 1 :snapshot content})
                     (assoc-in ["items" 0 "status"] "confirmed") (assoc-in ["items" 0 "reviewer"] "测试"))
        original (assoc content "drawing_book" {"schema_version" "1.0.0" "active_id" "s1"
                                                "project" {"company" "" "project_name" "" "project_number" "" "client" "" "discipline" ""}
                                                "sheets" [(sheet "s1" "pfd" content) (sheet "s2" "pid" (assoc content "pid" pid-data))]})
        _ (store/create-asset! db "drawing" id "测试" original "初始")
        grouping (store/create-model-migration-plan! db id 1 {"s1" "a" "s2" "a"})
        _ (store/commit-model-migration! db id 1 (:id grouping))
        old (get-in (store/get-shared-model-revision db id 2) [:draft "models" "a"])
        feed (first (get old "streams"))
        unit {"id" "mix-new" "name" "合成设备" "type" "other" "ports" [{"id" "in" "direction" "in"} {"id" "out" "direction" "out"}]}
        bridge (assoc feed "id" "bridge" "name" "合成物流" "from" {"unit_id" "mix-new" "port_id" "out"})
        incoming (-> old (update "units" conj unit) (assoc-in ["streams" 0 "to"] {"unit_id" "mix-new" "port_id" "in"}) (update "streams" conj bridge))
        source (.getBytes (json/write-str incoming) "UTF-8")
        digest (.digest (java.security.MessageDigest/getInstance "SHA-256") source)
        sha (apply str (map (fn [byte] (format "%02x" (bit-and 255 byte))) digest))]
    {:original original :old old :incoming incoming :source source :sha sha
     :selection ["unit:add:mix-new" "stream:add:bridge" "stream:endpoint:feed:to"]}))

(deftest reimport-oversize-generated-version-rolls-back-everything
  (with-database
    (fn [db]
      (let [{:keys [original source sha selection]} (synthetic-reimport-setup db "oversize-generated")]
        (with-redefs [aspen-to-pid.limits/max-serialized-snapshot-bytes 1]
          (let [response ((web/handler db) {:request-method :post
                            :uri "/api/drawings/oversize-generated/versions/2/shared-models/a/reimport-file-preview"
                            :headers {"content-type" "application/json" "x-structural-selection" (str/join "," selection)
                                      "x-source-sha256" sha}
                            :body (java.io.ByteArrayInputStream. source)})
                result (json/read-str (:body response))]
            (is (= 200 (:status response)))
            (is (true? (get-in result ["book_preview" "available"])))
            (is (false? (get-in result ["book_preview" "snapshot_size_ok"])))
            (is (pos? (get-in result ["book_preview" "snapshot_size_bytes"]))))
          (is (= :too-large (code-of #(store/commit-reimport! db "oversize-generated" 2 "a" source selection sha)))))
        (is (= [2 1] (mapv :version (store/list-versions db "drawing" "oversize-generated"))))
        (is (= original (:snapshot (store/get-version db "drawing" "oversize-generated" nil))))
        (is (= :not-found (code-of #(store/get-reimport-evidence db "oversize-generated" 3))))))))

(deftest reimport-commit-atomically-saves-book-source-provenance-and-audit
  (with-database
    (fn [db]
      (let [{:keys [original source sha selection]} (synthetic-reimport-setup db "commit-source")
            result (store/commit-reimport! db "commit-source" 2 "a" source selection sha)
            saved (get-in result [:drawing :snapshot]) evidence (store/get-reimport-evidence db "commit-source" 3)
            page2 (get-in saved ["drawing_book" "sheets" 1 "snapshot"])]
        (is (= 3 (get-in result [:drawing :version])))
        (is (= [1 0 0] (mapv :has_reimport_evidence (store/list-versions db "drawing" "commit-source"))))
        (is (= 3 (:selected_count result)))
        (is (= "mix-new" (get-in saved ["case" "streams" 0 "to" "unit_id"])))
        (is (= "mix-new" (get-in page2 ["case" "streams" 0 "to" "unit_id"])))
        (is (= "imported" (get-in saved ["case" "streams" 0 "field_provenance" "to" "origin"])))
        (is (.contains (get-in saved ["case" "streams" 0 "field_provenance" "to" "source_reference"]) sha))
        (is (nil? (get-in saved ["routes" "stream:feed"])))
        (is (nil? (get-in page2 ["routes" "stream:feed"])))
        (is (= [{"x" 3 "y" 4}] (get-in saved ["routes" "stream:cooled"])))
        (is (= "needs-review" (get-in page2 ["pid" "items" 0 "status"])))
        (is (= ":reimport/commit" (get-in saved ["edit_journal" 0 "event"])))
        (is (= ":reimport/commit" (get-in page2 ["edit_journal" 0 "event"])))
        (is (nil? (get-in saved ["edit_journal" 0 "editor"])))
        (is (= 2 (:base_version evidence)))
        (is (= selection (:selection evidence)))
        (is (= 3 (count (:changes evidence))))
        (is (= sha (:source_sha256 evidence)))
        (is (java.util.Arrays/equals ^bytes source ^bytes (:source_bytes evidence)))
        (is (= original (:snapshot (store/get-version db "drawing" "commit-source" 2))))
        (is (= :conflict (code-of #(store/commit-reimport! db "commit-source" 2 "a" source selection sha))))))))

(deftest reimport-commit-rolls-back-on-evidence-failure-and-blocks-candidate-removal
  (with-database
    (fn [db]
      (let [{:keys [old source sha selection]} (synthetic-reimport-setup db "commit-rollback")
            failed (code-of (fn [] (with-redefs [repo/insert-reimport-evidence! (fn [& _] (throw (ex-info "模拟失败" {:error/code :invalid})))]
                                     (store/commit-reimport! db "commit-rollback" 2 "a" source selection sha))))
            removed (update old "streams" (fn [streams] (filterv #(not= "feed" (get % "id")) streams)))
            bad-source (.getBytes (json/write-str removed) "UTF-8")
            bad-digest (.digest (java.security.MessageDigest/getInstance "SHA-256") bad-source)
            bad-sha (apply str (map (fn [byte] (format "%02x" (bit-and 255 byte))) bad-digest))]
        (is (= :invalid failed))
        (is (= 2 (:version (store/get-version db "drawing" "commit-rollback" nil))))
        (is (= :not-found (code-of #(store/get-reimport-evidence db "commit-rollback" 3))))
        (is (= :invalid (code-of #(store/commit-reimport! db "commit-rollback" 2 "a" bad-source ["stream:remove:feed"] bad-sha))))
        (is (= :conflict (code-of #(store/commit-reimport! db "commit-rollback" 2 "a" source selection (apply str (repeat 64 "0"))))))
        (is (= 2 (:version (store/get-version db "drawing" "commit-rollback" nil))))))))

(deftest concurrent-reimport-commits-allow-only-one-writer
  (with-database
    (fn [db]
      (let [{:keys [source sha selection]} (synthetic-reimport-setup db "commit-race")
            other (store/open-database! (:path db)) start (promise)
            commit (fn [connection] @start (try (get-in (store/commit-reimport! connection "commit-race" 2 "a" source selection sha) [:drawing :version])
                                                (catch clojure.lang.ExceptionInfo error (:error/code (ex-data error)))))
            a (future (commit db)) b (future (commit other))]
        (deliver start true)
        (is (= #{3 :conflict} #{@a @b}))
        (is (= [3 2 1] (mapv :version (store/list-versions db "drawing" "commit-race"))))
        (is (= sha (:source_sha256 (store/get-reimport-evidence db "commit-race" 3))))))))

(deftest reimport-commit-http-requires-confirmation-and-exposes-exact-evidence
  (with-database
    (fn [db]
      (let [{:keys [source sha selection]} (synthetic-reimport-setup db "commit-http")
            prefix (.getBytes (json/write-str selection) "UTF-8") bytes (byte-array (concat prefix source))
            handler (web/handler db)
            post (fn [headers] (handler {:request-method :post :uri "/api/drawings/commit-http/versions/2/shared-models/a/reimports"
                                         :headers (merge {"content-type" "application/octet-stream" "x-source-sha256" sha
                                                          "x-selection-byte-length" (str (alength prefix))} headers)
                                         :body (io/input-stream bytes)}))
            get-url (fn [path] (handler {:request-method :get :uri path}))]
        (is (= 422 (:status (post {}))))
        (is (= 422 (:status (post {"x-reimport-confirm" "apply" "host" "example.test" "origin" "https://elsewhere.test"}))))
        (is (= 409 (:status (post {"x-reimport-confirm" "apply" "x-source-sha256" (apply str (repeat 64 "0"))}))))
        (is (= 2 (:version (store/get-version db "drawing" "commit-http" nil))))
        (let [response (post {"x-reimport-confirm" "apply"}) data (json/read-str (:body response))
              evidence-response (get-url "/api/drawings/commit-http/versions/3/reimport-evidence/0")
              evidence (json/read-str (:body evidence-response))
              download (get-url "/api/drawings/commit-http/versions/3/reimport-source")]
          (is (= 201 (:status response)))
          (is (= 3 (get-in data ["drawing" "version"])))
          (is (= 200 (:status evidence-response)))
          (is (= 3 (get evidence "total")))
          (is (= sha (get evidence "source_sha256")))
          (is (not (contains? evidence "source_bytes")))
          (is (= 200 (:status download)))
          (is (= "no-store" (get-in download [:headers "Cache-Control"])))
          (is (java.util.Arrays/equals ^bytes source ^bytes (.readAllBytes ^java.io.InputStream (:body download))))
          (is (= 422 (:status (get-url "/api/drawings/commit-http/versions/3/reimport-evidence/-1"))))
          (is (= 404 (:status (get-url "/api/drawings/commit-http/versions/2/reimport-evidence/0"))))
          (is (= 409 (:status (post {"x-reimport-confirm" "apply"})))))))))

(deftest reimport-commit-outcome-never-overwrites-later-drawing-changes
  (let [db {:case {:title "原模型"} :drawing_book {:active_id "s1"}
            :remote {:drawing-id "drawing-a" :drawing-base 2 :drawing-shared {:page_models {:s1 "model-a"}}}}
        context (server-state/context db) before {:case {:title "原模型"} :positions {"unit:a" {:x 1 :y 2}}}
        working (assoc db :reimport-commit {:token "t1" :context context :before before})]
    (is (= :apply (server-state/commit-outcome working "t1" before)))
    (is (= :preserve (server-state/commit-outcome working "t1" (assoc-in before [:positions "unit:a" :x] 50))))
    (is (= :preserve (server-state/commit-outcome (assoc-in working [:case :title] "修改") "t1" before)))
    (is (= :preserve (server-state/commit-outcome (assoc-in working [:drawing_book :active_id] "s2") "t1" before)))
    (is (= :ignore (server-state/commit-outcome working "other" before)))
    (is (= :ignore (server-state/commit-outcome (dissoc working :reimport-commit) "t1" before)))))

(deftest unrepresented-reimport-differences-page-and-preserve-exclusions
  (with-database
    (fn [db]
      (let [units (mapv (fn [index] {"id" (format "u-%02d" index) "name" "合成设备" "type" "other"
                                    "ports" [{"id" "in" "direction" "in"}]}) (range 25))
            content (update-in (base) ["case" "units"] into units)
            content (assoc-in content ["case" "schema_version"] "0.2.0")
            original (assoc content "drawing_book" {"schema_version" "1.0.0" "active_id" "s1"
                                                   "project" {"company" "" "project_name" "测试" "project_number" "" "client" "" "discipline" ""}
                                                   "sheets" [(sheet "s1" "pfd" content) (sheet "s2" "pid" content)]})
            _ (store/create-asset! db "drawing" "remaining-pages" "测试" original "初始")
            grouping (store/create-model-migration-plan! db "remaining-pages" 1 {"s1" "a" "s2" "a"})
            _ (store/commit-model-migration! db "remaining-pages" 1 (:id grouping))
            old (get-in (store/get-shared-model-revision db "remaining-pages" 2) [:draft "models" "a"])
            incoming (-> old (assoc "title" "变更标题") (assoc-in ["units" 0 "name"] "未选设备名") (assoc-in ["units" 0 "tag"] nil)
                         (update "units" (fn [items] (mapv (fn [item]
                           (if (.startsWith (get item "id") "u-")
                             (assoc item "field_provenance" {"name" {"origin" "manual" "original_origin" "unknown" "original_json" "null"}})
                             item)) items))))
            _ (is (contract/valid-case? incoming))
            source (.getBytes (json/write-str incoming) "UTF-8") handler (web/handler db)
            post (fn [headers body] (handler {:request-method :post
                    :uri "/api/drawings/remaining-pages/versions/2/shared-models/a/reimport-file-preview"
                    :headers (merge {"content-type" "application/json"} headers) :body (io/input-stream body)}))
            first-data (json/read-str (:body (post {} source))) sha (get first-data "file_sha256")
            second-response (post {"x-source-sha256" sha "x-unrepresented-offset" "20"} source)
            second-data (json/read-str (:body second-response))
            first-page (get-in first-data ["structural_plan" "unrepresented_differences"])
            second-page (get-in second-data ["structural_plan" "unrepresented_differences"])
            selected-data (json/read-str (:body (post {"x-source-sha256" sha "x-structural-selection" "case:field:title"} source)))]
        (is (= 200 (:status second-response)))
        (is (= 20 (count (get first-page "items"))))
        (is (= 5 (count (get second-page "items"))))
        (is (= 25 (count (set (map #(get % "path") (concat (get first-page "items") (get second-page "items")))))))
        (is (true? (get first-page "exceeds_preview_limit")))
        (is (true? (get second-page "exceeds_preview_limit")))
        (is (false? (get second-page "truncated")))
        (is (= 409 (:status (post {"x-unrepresented-offset" "20"} source))))
        (is (= 422 (:status (post {"x-unrepresented-offset" "-1"} source))))
        (is (= 28 (get-in selected-data ["book_preview" "remaining_total"])))
        (is (false? (get-in selected-data ["book_preview" "remaining_truncated"])))
        (let [result (store/commit-reimport! db "remaining-pages" 2 "a" source ["case:field:title"] sha)
              saved (get-in result [:drawing :snapshot]) evidence (store/get-reimport-evidence db "remaining-pages" 3)
              page (fn [offset] (json/read-str (:body (handler {:request-method :get :uri (str "/api/drawings/remaining-pages/versions/3/reimport-exclusions/" offset)}))))
              first-excluded (page 0) second-excluded (page 20)]
          (is (= 3 (get-in result [:drawing :version])))
          (is (= "变更标题" (get-in saved ["case" "title"])))
          (is (nil? (get-in saved ["case" "units" 3 "field_provenance"])))
          (is (= 28 (count (:exclusions evidence))))
          (let [tag (first (filter #(= "/units[id=column-01]/tag" (get % "path")) (:exclusions evidence)))]
            (is (false? (get tag "before_present")))
            (is (true? (get tag "after_present")))
            (is (nil? (get tag "after"))))
          (is (some #(= "/field_provenance" (get % "path")) (:exclusions evidence)))
          (is (= (get-in old ["units" 0 "name"]) (get-in saved ["case" "units" 0 "name"])))
          (is (some #(= "/units[id=column-01]/name" (get % "path")) (:exclusions evidence)))
          (is (true? (get first-excluded "recorded")))
          (is (= 28 (get first-excluded "total")))
          (is (= 20 (count (get first-excluded "items"))))
          (is (= 8 (count (get second-excluded "items"))))
          (is (= 28 (count (set (map #(get % "path") (concat (get first-excluded "items") (get second-excluded "items")))))))
          (is (= :conflict (code-of #(store/commit-reimport! db "remaining-pages" 2 "a" source ["case:field:title"] sha)))))))))

(deftest reimport-25-operations-commits-and-exposes-all-paged-evidence
  (with-database
    (fn [db]
      (let [{:keys [old original]} (synthetic-reimport-setup db "batch-25")
            units (mapv (fn [index] {"id" (format "batch-%02d" index) "name" "合成设备" "type" "other"
                                    "ports" [{"id" "in" "direction" "in"}]}) (range 25))
            incoming (-> old (update "units" into units)
                         (assoc-in ["units" 3 "field_provenance" "name"]
                                   {"origin" "manual" "original_origin" "unknown" "original_json" "null"}))
            source (.getBytes (json/write-str incoming) "UTF-8")
            digest (.digest (java.security.MessageDigest/getInstance "SHA-256") source)
            sha (apply str (map (fn [byte] (format "%02x" (bit-and 255 byte))) digest))
            chosen (mapv #(format "unit:add:batch-%02d" %) (range 25))
            failed (code-of (fn [] (with-redefs [repo/insert-reimport-evidence! (fn [& _] (throw (ex-info "模拟失败" {:error/code :invalid})))]
                                      (store/commit-reimport! db "batch-25" 2 "a" source chosen sha))))]
        (is (= :invalid failed))
        (is (= 2 (:version (store/get-version db "drawing" "batch-25" nil))))
        (is (= :not-found (code-of #(store/get-reimport-evidence db "batch-25" 3))))
        (let [result (store/commit-reimport! db "batch-25" 2 "a" source chosen sha)
              saved (get-in result [:drawing :snapshot]) evidence (store/get-reimport-evidence db "batch-25" 3)
              handler (web/handler db)
              get-page (fn [offset] (json/read-str (:body (handler {:request-method :get :uri (str "/api/drawings/batch-25/versions/3/reimport-evidence/" offset)}))))
              first-page (get-page 0) second-page (get-page 20)]
          (is (= 25 (:selected_count result)))
          (is (= 28 (count (get-in saved ["case" "units"]))))
          (is (= "imported" (get-in saved ["case" "units" 3 "field_provenance" "name" "origin"])))
          (is (some #(= "/units[id=batch-00]/field_provenance/name/origin" (get % "path")) (:exclusions evidence)))
          (is (= 28 (count (get-in saved ["drawing_book" "sheets" 1 "snapshot" "case" "units"]))))
          (is (= original (:snapshot (store/get-version db "drawing" "batch-25" 2))))
          (is (java.util.Arrays/equals ^bytes source ^bytes (:source_bytes evidence)))
          (is (= 20 (count (get first-page "items"))))
          (is (= 5 (count (get second-page "items"))))
          (is (= (set chosen) (set (map #(get % "key") (concat (get first-page "items") (get second-page "items"))))))
          (is (= :conflict (code-of #(store/commit-reimport! db "batch-25" 2 "a" source chosen sha)))))))))

(deftest reimport-commit-preserves-100-operations
  (with-database
    (fn [db]
      (let [{:keys [old]} (synthetic-reimport-setup db "batch-100")
            units (mapv (fn [index] {"id" (format "batch100-%02d" index) "name" "合成设备" "type" "other"
                                    "ports" [{"id" "in" "direction" "in"}]}) (range 97))
            incoming (-> old (update "units" into units)
                         (assoc-in ["units" 0 "name"] "合成设备 A")
                         (assoc-in ["units" 1 "name"] "合成设备 B")
                         (assoc-in ["units" 2 "name"] "合成设备 C"))
            source (.getBytes (json/write-str incoming) "UTF-8")
            digest (.digest (java.security.MessageDigest/getInstance "SHA-256") source)
            sha (apply str (map (fn [byte] (format "%02x" (bit-and 255 byte))) digest))
            chosen (mapv :key (:operations (reimport-plan/structural-plan old incoming)))]
        (is (= 100 (count chosen)))
        (is (= :invalid (code-of #(store/commit-reimport! db "batch-100" 2 "a" source (conj chosen "unit:add:extra") sha))))
        (is (= 2 (:version (store/get-version db "drawing" "batch-100" nil))))
        (let [result (store/commit-reimport! db "batch-100" 2 "a" source chosen sha)
              evidence (store/get-reimport-evidence db "batch-100" 3)]
          (is (= 100 (:selected_count result)))
          (is (= 100 (count (:changes evidence))))
          (is (= 100 (count (get-in result [:drawing :snapshot "case" "units"]))))
          (is (= (set chosen) (set (:selection evidence)))))))))

(deftest reimport-1000-operations-are-atomic-and-auditable
  (with-database
    (fn [db]
      (let [content (-> (base) (assoc-in ["case" "schema_version"] "0.2.0")
                        (assoc-in ["case" "provenance" "origin"] "manual")
                        (assoc-in ["case" "simulation" "run_status"] "unknown"))
            units (mapv (fn [index] {"id" (format "bulk-u-%03d" index) "name" "合成设备" "type" "other"
                                     "ports" (mapv (fn [port] {"id" (format "p-%02d" port) "direction" "in"}) (range 10))}) (range 97))
            content (update-in content ["case" "units"] into units)
            original (assoc content "drawing_book" {"schema_version" "1.0.0" "active_id" "s1"
                                                     "project" {"company" "" "project_name" "" "project_number" "" "client" "" "discipline" ""}
                                                     "sheets" [(sheet "s1" "pfd" content) (sheet "s2" "pid" content)]})
            _ (store/create-asset! db "drawing" "batch-1000" "批量合成" original "初始")
            grouping (store/create-model-migration-plan! db "batch-1000" 1 {"s1" "a" "s2" "a"})
            _ (store/commit-model-migration! db "batch-1000" 1 (:id grouping))
            old (get-in (store/get-shared-model-revision db "batch-1000" 2) [:draft "models" "a"])
            components (mapv (fn [index] {"id" (format "bulk-c-%03d" index) "name" "合成组分" "cas" nil}) (range 198))
            incoming (-> old (update "components" into components)
                         (update "units" #(mapv (fn [unit] (update unit "ports" (fn [ports] (mapv (fn [port] (assoc port "side" "left")) ports)))) %)))
            source (.getBytes (json/write-str incoming) "UTF-8")
            sha (apply str (map (fn [byte] (format "%02x" (bit-and 255 byte)))
                                (.digest (java.security.MessageDigest/getInstance "SHA-256") source)))
            all (mapv :key (:operations (reimport-plan/structural-plan old incoming)))
            chosen (vec (take 1000 all))]
        (is (contract/valid-case? incoming))
        (is (> (count all) 1000))
        (is (= 1000 (count chosen)))
        (is (= :invalid (code-of #(store/commit-reimport! db "batch-1000" 2 "a" source (conj chosen "extra") sha))))
        (is (= :invalid (code-of (fn [] (with-redefs [repo/insert-reimport-evidence! (fn [& _] (throw (ex-info "模拟失败" {:error/code :invalid})))]
                                          (store/commit-reimport! db "batch-1000" 2 "a" source chosen sha))))))
        (is (= 2 (:version (store/get-version db "drawing" "batch-1000" nil))))
        (is (= :not-found (code-of #(store/get-reimport-evidence db "batch-1000" 3))))
        (let [saved (store/commit-reimport! db "batch-1000" 2 "a" source chosen sha)
              snapshot (get-in saved [:drawing :snapshot]) proof (store/get-reimport-evidence db "batch-1000" 3)]
          (is (= 3 (get-in saved [:drawing :version])))
          (is (= 1000 (:selected_count saved) (count (:changes proof))))
          (is (= (set chosen) (set (:selection proof))))
          (is (= (seq source) (seq (:source_bytes proof))))
          (is (= (get snapshot "case") (get-in snapshot ["drawing_book" "sheets" 1 "snapshot" "case"])))
          (is (= original (:snapshot (store/get-version db "drawing" "batch-1000" 2)))))))))

(deftest oversized-remaining-differences-block-preview-and-atomic-commit
  (with-database
    (fn [db]
      (let [{:keys [source sha selection]} (synthetic-reimport-setup db "oversized-remaining")
            original evidence/process-differences-page
            simulate (fn [before after offset limit]
                       (if (= 20000 limit) {:items [] :truncated true :offset offset :any_difference true}
                         (original before after offset limit)))
            handler (web/handler db)
            response (with-redefs [evidence/process-differences-page simulate]
                       (handler {:request-method :post
                                 :uri "/api/drawings/oversized-remaining/versions/2/shared-models/a/reimport-file-preview"
                                 :headers {"content-type" "application/json" "x-source-sha256" sha
                                           "x-structural-selection" (clojure.string/join "," selection)}
                                 :body (io/input-stream source)}))
            data (json/read-str (:body response))
            result (with-redefs [evidence/process-differences-page simulate]
                     (code-of #(store/commit-reimport! db "oversized-remaining" 2 "a" source selection sha)))]
        (is (= 200 (:status response)))
        (is (true? (get-in data ["book_preview" "remaining_truncated"])))
        (is (= :invalid result))
        (is (= 2 (:version (store/get-version db "drawing" "oversized-remaining" nil))))
        (is (= :not-found (code-of #(store/get-reimport-evidence db "oversized-remaining" 3))))))))

(deftest exclusion-migration-refuses-destructive-rollback
  (with-database
    (fn [db]
      (let [{:keys [source sha selection]} (synthetic-reimport-setup db "exclusion-rollback")
            _ (store/commit-reimport! db "exclusion-rollback" 2 "a" source selection sha)
            config {:store :database :migration-dir "migrations" :db {:datasource (:datasource db)}}
            _ (migratus/rollback config) ;; 先回退空的校审记录表。
            _ (migratus/rollback config) ;; 先回退空的知识库版本表。
            _ (migratus/rollback config) ;; 回退仅含迁移记录的会话表。
            _ (migratus/rollback config) ;; CAD 导出基线表为空。
            _ (migratus/rollback config) ;; 新映射附件表为空。
            _ (migratus/rollback config) ;; 支路草稿表为空，先回退。
            _ (migratus/rollback config) ;; 先移除空的输入源证据表，才能验证上一迁移的回滚保护。
            failed? (try (migratus/rollback config) false (catch Exception _ true))]
        (is failed?)
        (is (= 3 (:version (store/get-version db "drawing" "exclusion-rollback" nil))))
        (is (vector? (:exclusions (store/get-reimport-evidence db "exclusion-rollback" 3))))
        (is (= sha (:source_sha256 (store/get-reimport-evidence (store/open-database! (:path db)) "exclusion-rollback" 3)))))))
  (with-database
    (fn [db]
      (let [config {:store :database :migration-dir "migrations" :db {:datasource (:datasource db)}}
            {:keys [source sha selection]} (synthetic-reimport-setup db "migration-legacy")]
        (store/commit-reimport! db "migration-legacy" 2 "a" source selection sha)
        ;; 仅在临时测试库中模拟升级前尚无该列的证据记录。
        (jdbc/execute! (:datasource db) ["UPDATE reimport_evidence SET excluded_json = NULL WHERE drawing_id = ?" "migration-legacy"])
        (migratus/rollback config) ;; 先回退空的校审记录表。
        (migratus/rollback config) ;; 先回退空的知识库版本表。
        (migratus/rollback config) ;; 回退仅含迁移记录的会话表。
        (migratus/rollback config) ;; CAD 导出基线表为空。
        (migratus/rollback config) ;; 新映射附件表为空。
        (migratus/rollback config) ;; 先回退空的支路草稿迁移。
        (migratus/rollback config) ;; 先回退空的输入源证据迁移。
        (migratus/rollback config)
        (migratus/migrate config)
        (is (= 3 (:version (store/get-version db "drawing" "migration-legacy" nil))))
        (is (= [3 2 1] (mapv :version (store/list-versions db "drawing" "migration-legacy"))))
        (is (= sha (:source_sha256 (store/get-reimport-evidence db "migration-legacy" 3))))
        (is (nil? (:exclusions (store/get-reimport-evidence db "migration-legacy" 3))))))))

(deftest reimport-explicit-design-conditions-are-selected-and-audited
  (with-database
    (fn [db]
      (let [original-temperature {"value" 350 "source_reference" "旧人工依据"}
            original-pressure {"value" 300000 "source_reference" "旧压力依据"}
            content (-> (base)
                        (assoc-in ["case" "units" 0 "design_conditions"]
                                  {"temperature_k" original-temperature "pressure_pa_abs" original-pressure}))
            original (assoc content "drawing_book" {"schema_version" "1.0.0" "active_id" "s1"
                      "project" {"company" "" "project_name" "测试" "project_number" "" "client" "" "discipline" ""}
                      "sheets" [(sheet "s1" "pfd" content) (sheet "s2" "pid" content)]})
            _ (store/create-asset! db "drawing" "design-reimport" "测试" original "初始")
            grouping (store/create-model-migration-plan! db "design-reimport" 1 {"s1" "a" "s2" "a"})
            _ (store/commit-model-migration! db "design-reimport" 1 (:id grouping))
            old (get-in (store/get-shared-model-revision db "design-reimport" 2) [:draft "models" "a"])
            new-temperature {"value" 400 "source_reference" "输入方声明的设计依据"}
            incoming (-> old (assoc-in ["units" 0 "design_conditions" "temperature_k"] new-temperature)
                         (update-in ["units" 0 "design_conditions"] dissoc "pressure_pa_abs")
                         (update "units" #(vec (reverse %))))
            operations (:operations (reimport-plan/structural-plan old incoming))
            ops (into {} (map (juxt :key identity) operations))
            temp-key "unit:design:column-01:temperature_k" pressure-key "unit:design:column-01:pressure_pa_abs"
            one (reimport-plan/preview-selected-structure old incoming [temp-key])
            both (reimport-plan/preview-selected-structure old incoming [temp-key pressure-key])
            source (.getBytes (json/write-str incoming) "UTF-8")
            digest (.digest (java.security.MessageDigest/getInstance "SHA-256") source)
            sha (apply str (map (fn [byte] (format "%02x" (bit-and 255 byte))) digest))
            result (store/commit-reimport! db "design-reimport" 2 "a" source [temp-key] sha)
            saved (get-in result [:drawing :snapshot]) other (get-in saved ["drawing_book" "sheets" 1 "snapshot"])
            evidence (store/get-reimport-evidence db "design-reimport" 3) audit (first (:changes evidence))]
        (is (contract/valid-case? incoming))
        (is (= #{temp-key pressure-key} (set (keys ops))))
        (is (true? (:protected (get ops temp-key))))
        (is (= "/units/2/design_conditions/temperature_k" (:source_path (get ops temp-key))))
        (is (= original-pressure (get-in one [:candidate "units" 0 "design_conditions" "pressure_pa_abs"])))
        (is (nil? (get-in both [:candidate "units" 0 "design_conditions" "pressure_pa_abs"])))
        (is (= new-temperature (get-in saved ["case" "units" 0 "design_conditions" "temperature_k"])))
        (is (= original-pressure (get-in saved ["case" "units" 0 "design_conditions" "pressure_pa_abs"])))
        (is (= (get-in saved ["case" "units" 0 "design_conditions"]) (get-in other ["case" "units" 0 "design_conditions"])))
        (is (= "/units/2/design_conditions/temperature_k" (get audit "source_path")))
        (is (= original-temperature (json/read-str (get audit "before_json"))))
        (is (= new-temperature (json/read-str (get audit "after_json"))))
        (is (some #(= "/units[id=column-01]/design_conditions/pressure_pa_abs" (get % "path")) (:exclusions evidence)))
        (is (= original (get-in (store/get-version db "drawing" "design-reimport" 2) [:snapshot])))))))

(deftest removing-last-design-condition-does-not-leave-invalid-empty-object
  (let [old (assoc-in (get (base) "case") ["units" 0 "design_conditions" "temperature_k"]
                      {"value" 350 "source_reference" "测试依据"})
        incoming (update-in old ["units" 0] dissoc "design_conditions")
        selected ["unit:design:column-01:temperature_k"]
        result (reimport-plan/preview-selected-structure old incoming selected)]
    (is (true? (:model_valid result)))
    (is (not (contains? (get-in result [:candidate "units" 0]) "design_conditions")))
    (is (= incoming (:candidate result)))))

(deftest new-unit-design-conditions-require-separate-selection
  (with-database
    (fn [db]
      (let [{:keys [old original]} (synthetic-reimport-setup db "new-design-selection")
            unit {"id" "design-new" "name" "合成设备" "type" "other"
                  "ports" [{"id" "in" "direction" "in"}]
                  "design_conditions" {"temperature_k" {"value" 420 "source_reference" "温度来源声明"}
                                       "pressure_pa_abs" {"value" 500000 "source_reference" "压力来源声明"}}}
            incoming (-> old (update "units" #(vec (reverse %))) (update "units" conj unit))
            source (.getBytes (json/write-str incoming) "UTF-8")
            digest (.digest (java.security.MessageDigest/getInstance "SHA-256") source)
            sha (apply str (map (fn [byte] (format "%02x" (bit-and 255 byte))) digest))
            plan (reimport-plan/structural-plan old incoming)
            ops (into {} (map (juxt :key identity) (:operations plan)))
            add "unit:add:design-new" temp "unit:design:design-new:temperature_k" pressure "unit:design:design-new:pressure_pa_abs"
            only-unit (reimport-plan/preview-selected-structure old incoming [add])
            partial (reimport-plan/preview-selected-structure old incoming [add temp])
            all (reimport-plan/preview-selected-structure old incoming [add temp pressure])]
        (is (= #{add temp pressure} (set (keys ops))))
        (is (= [add] (:depends_on (get ops temp))))
        (is (= [add] (:depends_on (get ops pressure))))
        (is (= [{:operation temp :dependency add}] (:missing (reimport-plan/check-dependencies plan [temp]))))
        (is (not (contains? (last (get-in only-unit [:candidate "units"])) "design_conditions")))
        (is (= #{"temperature_k"} (set (keys (get-in partial [:candidate "units" 3 "design_conditions"])))))
        (is (= (get unit "design_conditions") (get-in all [:candidate "units" 3 "design_conditions"])))
        (is (= :invalid (code-of #(store/commit-reimport! db "new-design-selection" 2 "a" source [temp] sha))))
        (is (= :invalid (code-of (fn [] (with-redefs [repo/insert-reimport-evidence! (fn [& _] (throw (ex-info "模拟失败" {:error/code :invalid})))]
                                           (store/commit-reimport! db "new-design-selection" 2 "a" source [add temp] sha))))))
        (is (= 2 (:version (store/get-version db "drawing" "new-design-selection" nil))))
        (let [result (store/commit-reimport! db "new-design-selection" 2 "a" source [add temp] sha)
              saved (get-in result [:drawing :snapshot]) evidence (store/get-reimport-evidence db "new-design-selection" 3)
              audit (into {} (map (juxt #(get % "key") identity) (:changes evidence)))]
          (is (= #{"temperature_k"} (set (keys (get-in saved ["case" "units" 3 "design_conditions"])))))
          (is (= (get-in saved ["case" "units" 3 "design_conditions"]) (get-in saved ["drawing_book" "sheets" 1 "snapshot" "case" "units" 3 "design_conditions"])))
          (is (= "/units/3/design_conditions/temperature_k" (get-in audit [temp "source_path"])))
          (is (not (contains? (json/read-str (get-in audit [add "after_json"])) "design_conditions")))
          (is (some #(= "/units[id=design-new]/design_conditions/pressure_pa_abs" (get % "path")) (:exclusions evidence)))
          (is (= original (:snapshot (store/get-version db "drawing" "new-design-selection" 2)))))))))

(deftest new-unit-design-conditions-can-be-omitted-or-fully-adopted
  (doseq [adopt-all? [false true]]
    (with-database
      (fn [db]
        (let [{:keys [old]} (synthetic-reimport-setup db "new-design-modes")
              unit {"id" "design-new" "name" "合成设备" "type" "other" "ports" [{"id" "in" "direction" "in"}]
                    "design_conditions" {"temperature_k" {"value" 420 "source_reference" "温度声明"}
                                         "pressure_pa_abs" {"value" 500000 "source_reference" "压力声明"}}}
              incoming (update old "units" conj unit) source (.getBytes (json/write-str incoming) "UTF-8")
              digest (.digest (java.security.MessageDigest/getInstance "SHA-256") source)
              sha (apply str (map (fn [byte] (format "%02x" (bit-and 255 byte))) digest))
              selection (cond-> ["unit:add:design-new"] adopt-all?
                          (into ["unit:design:design-new:temperature_k" "unit:design:design-new:pressure_pa_abs"]))
              saved (get-in (store/commit-reimport! db "new-design-modes" 2 "a" source selection sha) [:drawing :snapshot])
              result-unit (last (get-in saved ["case" "units"])) evidence (store/get-reimport-evidence db "new-design-modes" 3)]
          (if adopt-all?
            (is (= (get unit "design_conditions") (get result-unit "design_conditions")))
            (do (is (not (contains? result-unit "design_conditions")))
                (is (some #(= "/units[id=design-new]/design_conditions" (get % "path")) (:exclusions evidence)))))
          (is (= (get result-unit "design_conditions")
                 (get-in saved ["drawing_book" "sheets" 1 "snapshot" "case" "units" 3 "design_conditions"]))))))))

(deftest new-stream-operating-fields-require-separate-selection
  (doseq [mode [:none :partial :all]]
    (with-database
      (fn [db]
        (let [{:keys [old incoming original selection]} (synthetic-reimport-setup db "new-stream-fields")
              incoming (-> incoming (assoc-in ["streams" 5 "temperature_k"] 320)
                           (assoc-in ["streams" 5 "pressure_pa_abs"] 250000)
                           (update "streams" #(vec (reverse %))))
              source (.getBytes (json/write-str incoming) "UTF-8")
              digest (.digest (java.security.MessageDigest/getInstance "SHA-256") source)
              sha (apply str (map (fn [byte] (format "%02x" (bit-and 255 byte))) digest))
              add "stream:add:bridge" temp "stream:field:bridge:temperature_k"
              pressure "stream:field:bridge:pressure_pa_abs" flow "stream:field:bridge:mass_flow_kg_h"
              fractions "stream:field:bridge:mass_fractions"
              fields [temp pressure flow fractions]
              plan (reimport-plan/structural-plan old incoming)
              ops (into {} (map (juxt :key identity) (:operations plan)))
              selected (into selection (case mode :none [] :partial [temp] :all fields))]
          (is (contract/valid-case? incoming))
          (is (every? #(= [add] (:depends_on (get ops %))) fields))
          (is (= [{:operation temp :dependency add}] (:missing (reimport-plan/check-dependencies plan [temp]))))
          (is (= :invalid (code-of #(store/commit-reimport! db "new-stream-fields" 2 "a" source [temp] sha))))
          (let [saved (get-in (store/commit-reimport! db "new-stream-fields" 2 "a" source selected sha) [:drawing :snapshot])
                item (last (get-in saved ["case" "streams"]))
                evidence (store/get-reimport-evidence db "new-stream-fields" 3)
                changes (into {} (map (juxt #(get % "key") identity) (:changes evidence)))]
            (is (= "bridge" (get item "id")))
            (is (= (if (= mode :none) nil 320) (get item "temperature_k")))
            (is (= (when (= mode :all) 250000) (get item "pressure_pa_abs")))
            (is (= (when (= mode :all) 100) (get item "mass_flow_kg_h")))
            (is (= (when (= mode :all) {"methanol" 0.5 "water" 0.5}) (get item "mass_fractions")))
            (is (= item (last (get-in saved ["drawing_book" "sheets" 1 "snapshot" "case" "streams"]))))
            (is (nil? (get-in item ["field_provenance" "pressure_pa_abs" "original_json"])))
            (is (= (when (= mode :all) "imported") (get-in item ["field_provenance" "pressure_pa_abs" "origin"])))
            (is (= "/streams/0" (get-in changes [add "source_path"])))
            (is (nil? (get (json/read-str (get-in changes [add "after_json"])) "mass_flow_kg_h")))
            (when (not= mode :none)
              (is (= "/streams/0/temperature_k" (get-in changes [temp "source_path"])))
              (is (false? (get-in changes [temp "before_present"]))))
            (when (not= mode :all)
              (is (some #(= "/streams[id=bridge]/pressure_pa_abs" (get % "path")) (:exclusions evidence))))
            (is (= original (:snapshot (store/get-version db "drawing" "new-stream-fields" 2))))))))))

(deftest new-stream-composition-requires-new-component-and-stream
  (let [old (-> (get (base) "case") (assoc-in ["provenance" "origin"] "manual")
                (assoc-in ["simulation" "run_status"] "unknown"))
        new-stream (-> (first (get old "streams")) (assoc "id" "new-feed" "name" "合成输入" "to" nil
                          "from" {"unit_id" "column-01" "port_id" "reserve"}
                          "mass_fractions" {"methanol" 0.4 "water" 0.4 "extra" 0.2}))
        ;; 显式新增出口端口，不推断真实工艺连接。
        incoming (-> old (update "components" conj {"id" "extra" "name" "合成组分" "cas" nil})
                     (update-in ["units" 0 "ports"] conj {"id" "reserve" "direction" "out"})
                     (update "streams" conj new-stream))
        plan (reimport-plan/structural-plan old incoming)
        key "stream:field:new-feed:mass_fractions"
        add "stream:add:new-feed"
        op (first (filter #(= key (:key %)) (:operations plan)))]
    (is (contract/valid-case? incoming))
    (is (= ["component:add:extra" add] (:depends_on op)))
    (is (= [{:operation key :dependency "component:add:extra"}]
           (:missing (reimport-plan/check-dependencies plan ["port:add:column-01:reserve" add key]))))
    (is (nil? (get-in (first (filter #(= add (:key %)) (:operations plan))) [:after "mass_fractions"])))
    (is (empty? (:missing (reimport-plan/check-dependencies plan (mapv :key (:operations plan))))))))

(deftest input-source-archive-http-preserves-page-and-version-bindings
  (with-database
    (fn [db]
      (let [model (get (base) "case") raw (.getBytes (json/write-str model) "UTF-8")
            second-raw (.getBytes (str " " (json/write-str model)) "UTF-8")
            info (fn [bytes] {"sha256" (apply str (map (fn [b] (format "%02x" (bit-and 255 b)))
                                                         (.digest (java.security.MessageDigest/getInstance "SHA-256") bytes)))
                              "size_bytes" (alength ^bytes bytes) "format" "contract-json"})
            content (assoc (base) "input_source" (info raw))
            book (-> (snapshot) (assoc "input_source" (info raw))
                     (assoc-in ["drawing_book" "sheets" 0 "snapshot"] content)
                     (assoc-in ["drawing_book" "sheets" 1 "snapshot"] (assoc content "input_source" (info second-raw))))
            _ (store/create-asset! db "drawing" "archive-http" "输入归档" book "初始")
            handler (web/handler db)
            url "/api/drawings/archive-http/versions/1/input-sources/"
            req (fn [method path bytes headers]
                  (handler {:request-method method :uri (str url path) :headers headers
                            :body (when bytes (java.io.ByteArrayInputStream. bytes))}))
            post (fn [page bytes] (req :post page bytes {"content-type" "application/octet-stream"}))]
        (is (= 404 (:status (req :get "s1" nil {}))))
        (is (= 422 (:status (post "s1" second-raw))))
        (is (= 422 (:status (req :post "s1" raw {"content-type" "application/octet-stream" "origin" "https://other.invalid" "host" "localhost"}))))
        (is (= 200 (:status (post "s1" raw))))
        (is (= 200 (:status (post "s2" second-raw))))
        (let [response (req :get "s1/file" nil {}) body (.readAllBytes ^java.io.InputStream (:body response))
              meta (json/read-str (:body (req :get "s2" nil {})))]
          (is (= 200 (:status response)))
          (is (= (seq raw) (seq body)))
          (is (= (get (info second-raw) "sha256") (get meta "source_sha256")))
          (is (not (contains? meta "source_bytes"))))
        (is (= 1 (:head_version (store/get-version db "drawing" "archive-http" nil))))))))

(deftest independent-history-scopes-identity-to-page-and-case
  (with-database
    (fn [db]
      (let [original (snapshot)
            unit {"id" "historical-u" "name" "测试设备" "type" "other" "ports" [{"id" "in" "direction" "in"}]}
            add-unit #(update-in % ["case" "units"] conj unit)
            first-content (add-unit (base))
            initial (-> original (merge first-content) (assoc-in ["drawing_book" "sheets" 0 "snapshot"] first-content))
            removed original
            other-page (update-in original ["drawing_book" "sheets" 1 "snapshot"] add-unit)
            reused-first (-> other-page (merge first-content) (assoc-in ["drawing_book" "sheets" 0 "snapshot"] first-content))
            alternative-content (assoc-in first-content ["case" "case_id"] "another-case")
            alternative (-> other-page (merge alternative-content) (assoc-in ["drawing_book" "sheets" 0 "snapshot"] alternative-content))]
        (store/create-asset! db "drawing" "independent-scope" "独立图页" initial "初始")
        (store/save-version! db "drawing" "independent-scope" 1 removed "删除")
        (is (= 3 (:version (store/save-version! db "drawing" "independent-scope" 2 other-page "另一图页"))))
        (is (= :invalid (code-of #(store/save-version! db "drawing" "independent-scope" 3 reused-first "原页复用"))))
        (is (= 4 (:version (store/save-version! db "drawing" "independent-scope" 3 alternative "另一案例"))))
        (is (= :invalid (code-of #(store/save-version! db "drawing" "independent-scope" 4 reused-first "切回旧案例"))))
        (is (= [4 3 2 1] (mapv :version (store/list-versions db "drawing" "independent-scope"))))))))

(deftest independent-history-checks-recreated-pages-without-cross-page-false-positives
  (with-database
    (fn [db]
      (let [original (snapshot)
            removed (update-in original ["drawing_book" "sheets"] #(vec (take 1 %)))
            fresh (update-in removed ["drawing_book" "sheets"] conj (sheet "s3" "pfd" (base)))
            different-case (assoc-in (base) ["case" "case_id"] "independent-other-case")
            reused-variant (update-in removed ["drawing_book" "sheets"] conj (sheet "S2" "pfd" different-case))]
        (store/create-asset! db "drawing" "independent-pages" "图页身份" original "初始")
        (store/save-version! db "drawing" "independent-pages" 1 removed "删除图页")
        (is (= :invalid (code-of #(store/save-version! db "drawing" "independent-pages" 2 original "重建旧图页"))))
        (is (= :invalid (code-of #(store/save-version! db "drawing" "independent-pages" 2 reused-variant "大小写变体和另一案例"))))
        (is (= 1 (:version (store/create-asset! db "drawing" "another-drawing" "不同图纸" original "初始"))))
        (is (= 3 (:version (store/save-version! db "drawing" "independent-pages" 2 fresh "新图页"))))
        (is (= [3 2 1] (mapv :version (store/list-versions db "drawing" "independent-pages"))))))))

(deftest independent-history-preserves-legacy-single-page-identity
  (with-database
    (fn [db]
      (let [plain (base)
            unit {"id" "legacy-u" "name" "测试设备" "type" "other" "ports" [{"id" "in" "direction" "in"}]}
            original (update-in plain ["case" "units"] conj unit)
            book (fn [content] (assoc content "drawing_book" {"schema_version" "1.0.0" "active_id" "sheet-1"
                                                              "project" {"company" "" "project_name" "" "project_number" "" "client" "" "discipline" ""}
                                                              "sheets" [(sheet "sheet-1" "pfd" content)]}))]
        (store/create-asset! db "drawing" "legacy-id" "旧单页" original "初始")
        (store/save-version! db "drawing" "legacy-id" 1 plain "删除")
        (is (= :invalid (code-of #(store/save-version! db "drawing" "legacy-id" 2 (book original) "转图册并复用"))))
        (let [variant (-> (book plain) (assoc-in ["drawing_book" "active_id"] "SHEET-1")
                          (assoc-in ["drawing_book" "sheets" 0 "id"] "SHEET-1"))]
          (is (= :invalid (code-of #(store/save-version! db "drawing" "legacy-id" 2 variant "旧单页大小写变体")))))
        (let [renamed (-> (book original) (assoc-in ["drawing_book" "active_id"] "other-page")
                          (assoc-in ["drawing_book" "sheets" 0 "id"] "other-page"))]
          (is (= :invalid (code-of #(store/save-version! db "drawing" "legacy-id" 2 renamed "绕过旧图页身份")))))
        (is (= 3 (:version (store/save-version! db "drawing" "legacy-id" 2 (book plain) "转图册"))))
        (is (= :invalid (code-of #(store/save-version! db "drawing" "legacy-id" 3 (book original) "图册复用"))))
        (is (= [3 2 1] (mapv :version (store/list-versions db "drawing" "legacy-id"))))))))

(deftest first-save-atomically-archives-original-input-by-page
  (with-database
    (fn [db]
      (let [raw (.getBytes (str (char 0xfeff) (json/write-str (get (base) "case"))) "UTF-8")
            sha (apply str (map (fn [b] (format "%02x" (bit-and 255 b)))
                                (.digest (java.security.MessageDigest/getInstance "SHA-256") raw)))
            source {"sha256" sha "size_bytes" (alength raw) "format" "contract-json"}
            content (assoc (base) "input_source" source)
            book (-> (snapshot) (assoc "input_source" source)
                     (assoc-in ["drawing_book" "sheets" 0 "snapshot"] content)
                     (assoc-in ["drawing_book" "sheets" 1 "snapshot"] content))
            handler (web/handler db)
            send (fn [pages bytes headers]
                   (let [meta (.getBytes (json/write-str {"name" "首次原子保存" "snapshot" book "input_source_pages" pages "client_drawing_id" "a7ff9cb1-4893-4599-8c99-40121feac183"}) "UTF-8")
                         joined (byte-array (+ (alength meta) (alength bytes)))]
                     (System/arraycopy meta 0 joined 0 (alength meta))
                     (System/arraycopy bytes 0 joined (alength meta) (alength bytes))
                     (handler {:request-method :post :uri "/api/assets/drawing"
                               :headers (merge {"content-type" "application/octet-stream"
                                                "x-drawing-metadata-length" (str (alength meta))} headers)
                               :body (java.io.ByteArrayInputStream. joined)})))]
        (doseq [response [(send ["s1" "s2"] (.getBytes "{}" "UTF-8") {})
                          (send ["s1" "missing"] raw {})
                          (send ["s1" "s1"] raw {})
                          (send ["s1"] raw {"x-drawing-metadata-length" "0"})
                          (send ["s1"] raw {"origin" "https://other.invalid" "host" "localhost"})]]
          (is (= 422 (:status response)))
          (is (empty? (store/list-assets db "drawing"))))
        (let [response (send ["s1" "s2"] raw {}) result (json/read-str (:body response)) id (get result "id")]
          (is (= 201 (:status response)))
          (is (= 1 (count (store/list-assets db "drawing"))))
          (let [retried (send ["s1" "s2"] raw {})]
            (is (= 201 (:status retried)))
            (is (= id (get (json/read-str (:body retried)) "id")))
            (is (= 409 (:status (send ["s1"] raw {}))))
            (is (= 409 (:status (send ["s1" "s2"] (.getBytes "{}" "UTF-8") {}))))
            (is (= 1 (count (store/list-assets db "drawing")))))
          (doseq [page ["s1" "s2"]]
            (is (= (seq raw) (seq (:source_bytes (store/get-input-source-evidence db id 1 page)))))))))))

(deftest input-source-inheritance-follows-version-and-page-identity
  (with-database
    (fn [db]
      (let [raw (.getBytes (json/write-str (get (base) "case")) "UTF-8")
            other (.getBytes (str " " (json/write-str (get (base) "case"))) "UTF-8")
            info (fn [bytes] {"sha256" (apply str (map (fn [b] (format "%02x" (bit-and 255 b)))
                                                        (.digest (java.security.MessageDigest/getInstance "SHA-256") bytes)))
                              "size_bytes" (alength ^bytes bytes) "format" "contract-json"})
            content (assoc (base) "input_source" (info raw))
            original (-> (snapshot) (assoc "input_source" (info raw))
                         (assoc-in ["drawing_book" "sheets" 0 "snapshot"] content)
                         (assoc-in ["drawing_book" "sheets" 1 "snapshot"] (assoc content "input_source" (info other))))
            changed (-> original
                        (assoc-in ["drawing_book" "sheets" 1 "snapshot" "input_source"] (info raw))
                        (update-in ["drawing_book" "sheets"] conj (sheet "s3" "pfd" content)))]
        (store/create-asset! db "drawing" "inherit-pages" "来源继承" original "初始")
        (store/archive-input-source! db "inherit-pages" 1 "s1" raw)
        (store/archive-input-source! db "inherit-pages" 1 "s2" other)
        (store/save-version! db "drawing" "inherit-pages" 1 changed "更改图页来源")
        (is (= (seq raw) (seq (:source_bytes (store/get-input-source-evidence db "inherit-pages" 2 "s1")))))
        (is (= :not-found (code-of #(store/get-input-source-evidence db "inherit-pages" 2 "s2"))))
        (is (= :not-found (code-of #(store/get-input-source-evidence db "inherit-pages" 2 "s3"))))
        (store/restore-version! db "drawing" "inherit-pages" 2 1 "恢复首版")
        (is (= (seq raw) (seq (:source_bytes (store/get-input-source-evidence db "inherit-pages" 3 "s1")))))
        (is (= (seq other) (seq (:source_bytes (store/get-input-source-evidence db "inherit-pages" 3 "s2")))))))))

(deftest boundary-reimport-is-explicit-and-retains-source
  (let [old (get (base) "case")
        value {"side" "from" "material" "原料" "location" "上游" "area" "ISBL"}
        incoming (assoc-in old ["streams" 0 "boundary"] value)
        key "stream:field:feed:boundary"
        plan (reimport-plan/structural-plan old incoming)
        candidate (reimport-plan/preview-selected-structure old incoming [key])
        provenance (reimport-provenance/preview-provenance old incoming (apply str (repeat 64 "a")) [key])]
    (is (contract/valid-case? incoming))
    (is (some #(= key (:key %)) (:operations plan)))
    (is (true? (:model_valid candidate)))
    (is (= value (get-in candidate [:candidate "streams" 0 "boundary"])))
    (is (true? (:available provenance)))
    (is (= "imported" (get-in provenance [:model "streams" 0 "field_provenance" "boundary" "origin"])))))

(deftest input-source-migration-refuses-to-discard-archived-files
  (with-database
    (fn [db]
      (let [raw (.getBytes (json/write-str (get (base) "case")) "UTF-8")
            sha (apply str (map (fn [b] (format "%02x" (bit-and 255 b)))
                                (.digest (java.security.MessageDigest/getInstance "SHA-256") raw)))
            content (assoc (base) "input_source" {"sha256" sha "size_bytes" (alength raw) "format" "contract-json"})
            _ (store/create-asset! db "drawing" "archive-rollback" "输入归档" content "初始")
            _ (store/archive-input-source! db "archive-rollback" 1 "legacy" raw)
            config {:store :database :migration-dir "migrations" :db {:datasource (:datasource db)}}
            _ (migratus/rollback config) ;; 先回退空的校审记录表。
            _ (migratus/rollback config) ;; 先回退空的知识库版本表。
            _ (migratus/rollback config) ;; 回退仅含迁移记录的会话表。
            _ (migratus/rollback config) ;; CAD 导出基线表为空。
            _ (migratus/rollback config) ;; 新映射附件表为空。
            _ (migratus/rollback config) ;; 先回退空的支路草稿迁移。
            failed? (try (migratus/rollback config) false (catch Exception _ true))]
        (is failed?)
        (is (= (seq raw) (seq (:source_bytes (store/get-input-source-evidence db "archive-rollback" 1 "legacy")))))))))

(deftest edit-shared-model-propagates-only-within-group
  (let [snap (update-in (snapshot) ["drawing_book" "sheets"] conj (sheet "s3" "pfd" (base)))
        run {:assignments {"s1" "A" "s2" "A" "s3" "B"}
             :saved snap :snapshot snap :base_version 1 :rows [{:op "rename"}]}
        candidate (-> snap
                      (assoc-in ["case" "units" 0 "name"] "共享改名")
                      (assoc-in ["drawing_book" "sheets" 0 "snapshot" "case" "units" 0 "name"] "共享改名"))
        scope (edit-shared/scope run candidate)
        proof {"kind" "pid" "nodes" [{}] "edges" [{}]}
        measurement {"id" "s2" "before" proof "after" (assoc proof "problem" true)}
        issues #(if (get % "problem") #{:overlap} #{})]
    (is (= ["s2"] (mapv #(get % "id") (:peers scope))))
    (is (= "共享改名" (get-in scope [:peers 0 "snapshot" "case" "units" 0 "name"])))
    (is (= (get-in snap ["drawing_book" "sheets" 1 "snapshot" "routes"])
           (get-in scope [:peers 0 "snapshot" "routes"])))
    (is (empty? (:peers (edit-shared/scope run snap))))
    (is (= 1 (:added (first (edit-shared/verify-pages scope [measurement] issues)))))
    (doseq [bad [[] [(assoc measurement "id" "s3")] [(assoc-in measurement ["after" "kind"] "pfd")]]]
      (is (thrown? clojure.lang.ExceptionInfo (edit-shared/verify-pages scope bad issues))))))
