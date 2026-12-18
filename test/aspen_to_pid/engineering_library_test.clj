(ns aspen-to-pid.engineering-library-test
  (:require [aspen-to-pid.engineering-library :as lib]
            [aspen-to-pid.knowledge-trace :as trace]
            [aspen-to-pid.store :as store]
            [aspen-to-pid.web :as web]
            [clojure.data.json :as json]
            [clojure.test :refer [deftest is]]))

(defn- database []
  (let [file (java.io.File/createTempFile "engineering-" ".sqlite")]
    (.deleteOnExit file)
    (store/open-database! (.getPath file))))

(defn- snapshot []
  {"case" (assoc (json/read-str (slurp "fixtures/synthetic/fine-methanol-water.json"))
                 "schema_version" "0.2.0" "engineering_basis" {"unresolved" "[知识参考 DIST-PC-017]"})
   "positions" {} "routes" {} "pid" nil "label_offsets" {} "edit_journal" []
   "symbols" (mapv (fn [[id kind]] {"id" id "kind" kind "name" id "shape" "rect" "color" "#ffffff" "source" "测试"})
                   [["t" "distillation-column"] ["h" "heat-exchanger"] ["p" "pump"] ["v" "vessel"] ["o" "other"]])
   "mapping" {"distillation-column" "t" "heat-exchanger" "h" "pump" "p" "vessel" "v" "other" "o"}})

(deftest edits-and-review-are-immutable
  (let [db (database) id "DIST-PC-017" handler (web/handler db)
        post (fn [body] (:status (handler {:request-method :post :uri (str "/api/knowledge/" id)
                                           :headers {"content-type" "application/json"}
                                           :body (java.io.ByteArrayInputStream. (.getBytes (json/write-str body) "UTF-8"))})))
        fields (-> (lib/history (:datasource db) id) first (select-keys lib/editable) (assoc :risk "核对回水温度"))
        edit {:action "edit" :actor "测试" :expected 1 :reason "补充说明" :fields fields}
        review {:action "approve" :actor "复核" :expected 2 :reason "已校对资料"}
        frozen (fn [v] (first (filter #(= id (get % "id"))
                                      (get-in (store/get-drawing-evidence db "test" v) [:evidence "pages" 0 "knowledge_usage"]))))]
    (is (= 422 (post (assoc edit :actor ""))))
    (is (= 422 (post (assoc-in edit [:fields :signal] ["inject"]))))
    (is (= 200 (post edit)))
    (is (= 409 (post edit)))
    (store/create-asset! db "drawing" "test" "测试" (snapshot) "初版")
    (is (= 1 (get (frozen 1) "revision")))
    (is (= 200 (post review)))
    (is (= 409 (post (assoc review :expected 3))))
    (is (= 200 (post (assoc edit :expected 3))))
    (is (= 200 (post (assoc review :expected 4 :action "reject"))))
    (store/save-version! db "drawing" "test" 1 (snapshot) "复核")
    (is (= ["approved" 3 "核对回水温度"] (mapv (frozen 2) ["status" "revision" "risk"])))
    (is (= 1 (get (frozen 1) "revision")))
    (is (= [5 4 3 2 1] (mapv :revision (lib/history (:datasource db) id))))))

(deftest match-live-relations-and-explicit-ports-only
  (let [catalog (lib/catalog (:datasource (database)))
        pid {"items" [{"id" "overhead-pic" "kind" "instrument" "symbol_code" "PIC" "stream_id" "overhead"}
                      {"id" "cws-control" "kind" "valve" "stream_id" "utility:candidate-cws"}]
             "utilities" [{"id" "candidate-cws" "fluid_code" "CWS" "unit_id" "condenser-01" "direction" "supply"}]
             "signals" [{"id" "overhead-pressure-control" "state" "draft"
                         "source_id" "overhead-pic" "target_id" "cws-control"}]}
        model (json/read-str (slurp "fixtures/synthetic/methanol-water-30-99-simulation.json"))
        refs (fn [p] (set (map :id (trace/references catalog model p))))]
    (is (= ["CHECK-EQUIPMENT_TAGS"]
           (mapv :id (trace/references catalog {"drawing_rules" {"require_equipment_tags" true}} nil))))
    (is (= 19 (count (filter #(= "塔压控制" (:category %)) catalog))))
    (is (= (count catalog) (count (set (map :id catalog)))))
    (is (= #{"DIST-UTILITY" "DIST-LOOP-04" "DIST-PC-017"} (refs pid)))
    (doseq [p [(assoc-in pid ["signals" 0 "state"] "withdrawn")
               (assoc-in pid ["items" 1 "status"] "rejected")
               (assoc-in pid ["items" 0 "symbol_code"] "PI")
               (assoc-in pid ["items" 0 "stream_id"] "feed")
               (assoc-in pid ["utilities" 0 "unit_id"] "other")
               (assoc-in pid ["utilities" 0 "fluid_code"] "STM")]]
      (is (not (contains? (refs p) "DIST-PC-017"))))
    (is (empty? (refs nil)))
    (is (= ["COLUMN_REFLUX_IN"]
           (mapv :id (trace/references catalog {"units" [{"id" "T" "process_role" "distillation-column"
                                                          "ports" [{"id" "p" "process_role" "reflux-in"}]}]} nil))))))
