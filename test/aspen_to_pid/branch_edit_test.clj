(ns aspen-to-pid.branch-edit-test
  (:require [aspen-to-pid.branch-edit :as edit]
            [aspen-to-pid.branch-topology :as topology]
            [aspen-to-pid.contract :as contract]
            [clojure.data.json :as json]
            [clojure.test :refer [deftest is]]))

(defn- original []
  (:candidate (topology/preview-upgrade (json/read-str (slurp "fixtures/synthetic/fine-methanol-water.json")))))
(defn- junction []
  {"id" "junction-a" "name" "合成支路" "source" {"origin" "unknown" "source_reference" nil}
   "ports" [{"id" "in" "direction" "in"} {"id" "out-a" "direction" "out"} {"id" "out-b" "direction" "out"}]})
(defn- branch-stream [model id port target]
  (let [first-stream (first (get model "streams"))
        source {"origin" "manual" "source_reference" "合成输入"}
        flow (if target (get first-stream "mass_flow_kg_h") nil)
        fractions (if target (get first-stream "mass_fractions") nil)]
    {"id" id "name" (str "合成 " id) "from" {"junction_id" "junction-a" "port_id" port} "to" target
     "temperature_k" nil "pressure_pa_abs" nil "mass_flow_kg_h" flow "mass_fractions" fractions
     "field_provenance" (cond-> {"name" source "from" source "to" source}
                           flow (assoc "mass_flow_kg_h" source) fractions (assoc "mass_fractions" source))}))
(defn- operations [model]
  (let [target (get-in model ["streams" 0 "to"])]
    [{"action" "add-junction" "junction" (junction)}
     {"action" "reconnect" "stream_id" "feed" "side" "to" "endpoint" {"junction_id" "junction-a" "port_id" "in"} "reason" "合成显式重连"}
     {"action" "add-stream" "stream" (branch-stream model "branch-a" "out-a" target)}
     {"action" "add-stream" "stream" (branch-stream model "branch-b" "out-b" nil)}]))

(deftest previews-explicit-split-without-mutating-source-or-inventing-values
  (let [base (original) result (edit/preview base (operations base)) candidate (:candidate result)
        stream (first (get candidate "streams")) source (get-in stream ["field_provenance" "to"])
        added (last (get candidate "streams"))]
    (is (:valid result))
    (is (= 4 (count (:changes result))))
    (is (= {"junction_id" "junction-a" "port_id" "in"} (get stream "to")))
    (is (= (get-in base ["streams" 0 "to"]) (json/read-str (get source "original_json"))))
    (is (= "manual" (get source "origin")))
    (is (= "合成显式重连" (get source "source_reference")))
    (is (nil? (get added "mass_flow_kg_h")))
    (is (nil? (get added "mass_fractions")))
    (is (= [] (get base "junctions")))
    (is (= "0.3.0" (get base "schema_version")))
    (is (= "unreviewed" (get-in candidate ["provenance" "review_status"])))
    (is (re-find #"未保存" (:note result)))))

(deftest explicit-flow-edits-retain-original-data-and-audit
  (let [base (original) initial (:candidate (edit/preview base (operations base)))
        action {"action" "change-stream-flow" "id" "branch-b" "value" 20 "reason" "合成流量依据"}
        changed (edit/preview initial [action]) stream (last (get-in changed [:candidate "streams"]))
        source (get-in stream ["field_provenance" "mass_flow_kg_h"])
        cleared (edit/preview (:candidate changed) [(assoc action "value" nil "reason" "改为待定")])
        retained (get-in cleared [:candidate "streams" 6 "field_provenance" "mass_flow_kg_h"])]
    (is (:valid changed))
    (is (= 20 (get stream "mass_flow_kg_h")))
    (is (nil? (get source "original_value")))
    (is (= "unknown" (get source "original_origin")))
    (is (= "合成流量依据" (:reason (last (:changes changed)))))
    (is (= source (:after_source (last (:changes changed)))))
    (is (:valid cleared))
    (is (= "改为待定" (get retained "source_reference")))
    (is (nil? (get retained "original_value")))
    (doseq [invalid [(assoc action "id" "missing") (assoc action "reason" " ")
                     (assoc action "value" -1) (assoc action "value" 1.0e16)
                     (assoc action "value" Double/POSITIVE_INFINITY) (assoc action "extra" true)]]
      (is (thrown? clojure.lang.ExceptionInfo (edit/preview initial [invalid]))))
    (is (thrown? clojure.lang.ExceptionInfo (edit/preview (:candidate changed) [(assoc action "value" 20.0)])))
    (let [prior (assoc-in initial ["streams" 6 "field_provenance" "mass_flow_kg_h"]
                          {"origin" "manual" "source_reference" "前次" "original_json" "12" "original_origin" "aspen-export"})
          result (edit/preview prior [action])]
      (is (= "12" (get-in result [:candidate "streams" 6 "field_provenance" "mass_flow_kg_h" "original_json"])))
      (is (= "aspen-export" (get-in result [:candidate "streams" 6 "field_provenance" "mass_flow_kg_h" "original_origin"]))))))

(deftest explicit-composition-edits-preserve-original-and-reject-invalid-values
  (let [base (original) initial (:candidate (edit/preview base (operations base)))
        action {"action" "change-stream-composition" "id" "branch-b" "fractions" {"methanol" 0.4 "water" 0.6} "reason" "组成依据"}
        changed (edit/preview initial [action]) stream (last (get-in changed [:candidate "streams"]))
        source (get-in stream ["field_provenance" "mass_fractions"])
        cleared (edit/preview (:candidate changed) [(assoc action "fractions" nil "reason" "改为待定")])
        retained (get-in cleared [:candidate "streams" 6 "field_provenance" "mass_fractions"])]
    (is (:valid changed))
    (is (= {"methanol" 0.4 "water" 0.6} (get stream "mass_fractions")))
    (is (= "null" (get source "original_json")))
    (is (= "组成依据" (:reason (last (:changes changed)))))
    (is (= source (:after_source (last (:changes changed)))))
    (is (:valid cleared))
    (is (= "null" (get retained "original_json")))
    (is (= "改为待定" (get retained "source_reference")))
    (doseq [invalid [(assoc action "id" "missing") (assoc action "reason" " ")
                     (assoc action "fractions" {}) (assoc action "fractions" "invalid") (assoc action "extra" true)]]
      (is (thrown? clojure.lang.ExceptionInfo (edit/preview initial [invalid]))))
    (doseq [invalid [{"methanol" 1.1} {"missing" 1} {"methanol" 0.2 "water" 0.2}]]
      (is (false? (:valid (edit/preview initial [(assoc action "fractions" invalid)])))))
    (is (thrown? clojure.lang.ExceptionInfo (edit/preview (:candidate changed) [action])))
    (let [prior (assoc-in initial ["streams" 6 "field_provenance" "mass_fractions"]
                          {"origin" "manual" "source_reference" "前次" "original_value" nil "original_origin" "aspen-export"})
          result (edit/preview prior [action])]
      (is (= "null" (get-in result [:candidate "streams" 6 "field_provenance" "mass_fractions" "original_json"])))
      (is (= "aspen-export" (get-in result [:candidate "streams" 6 "field_provenance" "mass_fractions" "original_origin"]))))))

(deftest composition-edit-does-not-truncate-large-original-provenance
  (let [base (original) candidate (:candidate (edit/preview base (operations base)))
        ids (mapv #(str "long-component-" % "-" (apply str (repeat 58 "x"))) (range 25))
        extra (mapv #(hash-map "id" % "name" % "cas" nil) ids)
        fractions (into {} (map #(vector % 0.04) ids))
        prior (-> candidate (update "components" into extra) (assoc-in ["streams" 6 "mass_fractions"] fractions))
        action {"action" "change-stream-composition" "id" "branch-b" "fractions" {"methanol" 1} "reason" "合成依据"}
        result (edit/preview prior [action])
        changed (:candidate result)
        source (get-in changed ["streams" 6 "field_provenance" "mass_fractions"])
        later (edit/preview changed [(assoc action "fractions" {"water" 1} "reason" "再次修改")])]
    (is (:candidate_contract_ok (topology/check-complete-candidate prior)))
    (is (> (count (json/write-str fractions)) 2000))
    (is (:valid result))
    (is (= fractions (json/read-str (get source "original_json"))))
    (is (= (get source "original_json") (get-in later [:candidate "streams" 6 "field_provenance" "mass_fractions" "original_json"])))
    (is (:candidate_contract_ok (topology/check-complete-candidate changed)))
    (let [formal (-> base (assoc "schema_version" "0.2.0") (dissoc "junctions"))]
      (is (contract/valid-case? formal))
      (is (not (contract/valid-case? (assoc-in formal ["streams" 0 "field_provenance" "mass_fractions"] source)))))
    (is (false? (:candidate_contract_ok (topology/check-complete-candidate
                 (assoc-in changed ["streams" 6 "field_provenance" "mass_fractions" "original_json"] (apply str (repeat 32768 "x")))))))
    (is (false? (:candidate_contract_ok (topology/check-complete-candidate
                 (assoc-in changed ["streams" 6 "field_provenance" "temperature_k" "original_json"] (apply str (repeat 2001 "x")))))))))

(deftest explicit-temperature-and-absolute-pressure-preserve-origins
  (let [base (original)
        action {"action" "change-stream-condition" "id" "feed" "field" "temperature_k" "value" 320 "reason" "合成温度依据"}
        pressure (assoc action "field" "pressure_pa_abs" "value" 101325 "reason" "合成绝压依据")
        result (edit/preview base [action pressure]) stream (first (get-in result [:candidate "streams"]))
        source (get-in stream ["field_provenance" "temperature_k"])
        cleared (edit/preview (:candidate result) [(assoc action "value" nil "reason" "改为待定")])]
    (is (:valid result))
    (is (= [320 101325] ((juxt #(get % "temperature_k") #(get % "pressure_pa_abs")) stream)))
    (is (nil? (get source "original_value")))
    (is (= "unknown" (get source "original_origin")))
    (is (= "合成绝压依据" (get-in stream ["field_provenance" "pressure_pa_abs" "source_reference"])))
    (is (= "temperature_k" (:field (first (:changes result)))))
    (is (:valid cleared))
    (is (= "改为待定" (get-in cleared [:candidate "streams" 0 "field_provenance" "temperature_k" "source_reference"])))
    (doseq [invalid [(assoc action "field" "mass_flow_kg_h") (assoc action "id" "missing")
                     (assoc action "reason" " ") (assoc action "value" 0) (assoc action "value" -1)
                     (assoc action "value" 1.0e13) (assoc pressure "value" 1.0e16)
                     (assoc action "value" Double/POSITIVE_INFINITY) (assoc action "extra" true)]]
      (is (thrown? clojure.lang.ExceptionInfo (edit/preview base [invalid]))))
    (is (thrown? clojure.lang.ExceptionInfo (edit/preview (:candidate result) [(assoc action "value" 320.0)])))
    (let [old (assoc-in base ["streams" 0 "field_provenance" "temperature_k"]
                        {"origin" "manual" "source_reference" "前次" "original_json" "315" "original_origin" "aspen-export"})
          updated (edit/preview old [action])]
      (is (= "315" (get-in updated [:candidate "streams" 0 "field_provenance" "temperature_k" "original_json"])))
      (is (= "aspen-export" (get-in updated [:candidate "streams" 0 "field_provenance" "temperature_k" "original_origin"]))))))

(deftest added-stream-conditions-require-separate-declared-sources
  (let [base (original) ops (operations base)
        with-values (-> ops (assoc-in [2 "stream" "temperature_k"] 315)
                        (assoc-in [2 "stream" "pressure_pa_abs"] 110000))
        source {"origin" "manual" "source_reference" "合成条件依据"}
        declared (-> with-values (assoc-in [2 "stream" "field_provenance" "temperature_k"] source)
                     (assoc-in [2 "stream" "field_provenance" "pressure_pa_abs"] source))]
    (is (thrown? clojure.lang.ExceptionInfo (edit/preview base with-values)))
    (is (thrown? clojure.lang.ExceptionInfo (edit/preview base (assoc-in with-values [2 "stream" "field_provenance" "temperature_k"] source))))
    (let [result (edit/preview base declared) stream (first (filter #(= "branch-a" (get % "id")) (get-in result [:candidate "streams"])))]
      (is (:valid result))
      (is (= [315 110000] ((juxt #(get % "temperature_k") #(get % "pressure_pa_abs")) stream)))
      (is (= source (get-in stream ["field_provenance" "temperature_k"]))))))

(deftest rejects-occupied-ports-and-returns-no-invalid-candidate
  (let [base (original)
        bad (assoc-in (operations base) [3 "stream" "from" "port_id"] "out-a")
        result (edit/preview base bad)]
    (is (false? (:valid result)))
    (is (not (contains? result :candidate)))
    (is (some #(= "PORT_OCCUPIED" (:code %)) (get-in result [:checks :issues])))
    (is (= [] (get base "junctions")))))

(deftest rejects-implicit-or-ambiguous-edits
  (let [base (original) add {"action" "add-junction" "junction" (junction)}
        first-result (edit/preview base [add]) candidate (:candidate first-result)
        no-source (update-in (operations base) [2 "stream"] dissoc "field_provenance")]
    (is (:valid first-result))
    (is (thrown? clojure.lang.ExceptionInfo (edit/preview candidate [add])))
    (is (thrown? clojure.lang.ExceptionInfo (edit/preview base no-source)))
    (is (thrown? clojure.lang.ExceptionInfo (edit/preview base [{"action" "reconnect" "stream_id" "feed" "side" "to" "endpoint" nil "reason" " "}])))
    (is (thrown? clojure.lang.ExceptionInfo (edit/preview base [(assoc add "unexpected" true)])))
    (is (thrown? clojure.lang.ExceptionInfo (edit/preview base [])))
    (is (thrown? clojure.lang.ExceptionInfo (edit/preview base (vec (repeat 101 add)))))
    (is (thrown? clojure.lang.ExceptionInfo (edit/preview (:candidate (edit/preview base (operations base)))
                                                         [{"action" "remove-junction" "id" "junction-a" "reason" "合成删除依据"}])))
    (let [removed (edit/preview candidate [{"action" "remove-junction" "id" "junction-a" "reason" "合成删除依据"}])]
      (is (:valid removed))
      (is (= [] (get-in removed [:candidate "junctions"]))))))

(deftest first-original-endpoint-and-source-survive-repeated-reconnections
  (let [base (original) target (get-in base ["streams" 0 "to"])
        operations [{"action" "add-junction" "junction" (junction)}
                    {"action" "reconnect" "stream_id" "feed" "side" "to" "endpoint" {"junction_id" "junction-a" "port_id" "in"} "reason" "第一次"}
                    {"action" "reconnect" "stream_id" "feed" "side" "to" "endpoint" target "reason" "第二次"}]
        result (edit/preview base operations) source (get-in result [:candidate "streams" 0 "field_provenance" "to"])]
    (is (:valid result))
    (is (= target (json/read-str (get source "original_json"))))
    (is (= "第二次" (get source "source_reference")))
    (is (= (or (get-in base ["streams" 0 "field_provenance" "to" "origin"]) "unknown") (get source "original_origin")))))

(deftest removed-junction-id-cannot-be-reintroduced-within-one-preview
  (let [base (original) add {"action" "add-junction" "junction" (junction)}
        initial (:candidate (edit/preview base [add]))
        remove {"action" "remove-junction" "id" "junction-a" "reason" "合成删除依据"}
        variant {"action" "add-junction" "junction" (assoc (junction) "id" "JUNCTION-A")}]
    (is (thrown? clojure.lang.ExceptionInfo (edit/preview initial [remove add])))
    (is (thrown? clojure.lang.ExceptionInfo (edit/preview initial [remove variant])))
    (is (thrown? clojure.lang.ExceptionInfo (edit/preview base [add remove add])))
    (is (= 1 (count (get initial "junctions"))))))

(deftest previews-explicit-port-changes-and-protects-occupied-or-retired-ids
  (let [base (original) add-j {"action" "add-junction" "junction" (junction)}
        add {"action" "add-junction-port" "junction_id" "junction-a" "port" {"id" "extra" "direction" "out"} "reason" "显式补充"}
        remove {"action" "remove-junction-port" "junction_id" "junction-a" "id" "extra" "reason" "不再需要"}
        added (edit/preview base [add-j add])
        removed (edit/preview (:candidate added) [remove])
        connected (:candidate (edit/preview base (operations base)))]
    (is (:valid added))
    (is (= "显式补充" (get-in added [:changes 1 :reason])))
    (is (= 4 (count (get-in added [:candidate "junctions" 0 "ports"]))))
    (is (:valid removed))
    (is (= 3 (count (get-in removed [:candidate "junctions" 0 "ports"]))))
    (is (thrown? clojure.lang.ExceptionInfo (edit/preview base [add-j add remove add])))
    (is (thrown? clojure.lang.ExceptionInfo (edit/preview base [add-j add remove (assoc-in add ["port" "id"] "EXTRA")])))
    (is (thrown? clojure.lang.ExceptionInfo (edit/preview connected [(assoc remove "id" "in")])))
    (is (thrown? clojure.lang.ExceptionInfo (edit/preview base [add-j (assoc add "reason" " ")])))
    (is (thrown? clojure.lang.ExceptionInfo (edit/preview base [add-j (assoc-in add ["port" "direction"] "unknown")])))
    (is (= [] (get base "junctions")))))

(deftest cannot-remove-final-port-of-a-junction
  (let [base (original) single (assoc (junction) "ports" [{"id" "only" "direction" "in"}])
        candidate (:candidate (edit/preview base [{"action" "add-junction" "junction" single}]))]
    (is (thrown? clojure.lang.ExceptionInfo
                 (edit/preview candidate [{"action" "remove-junction-port" "junction_id" "junction-a" "id" "only" "reason" "测试"}])))))

(deftest trusted-reservations-protect-identities-across-preview-batches
  (let [base (original) add {"action" "add-junction" "junction" (junction)}
        first-result (edit/preview-with-reservations base [add] nil)
        removed (edit/preview-with-reservations (:candidate first-result)
                    [{"action" "remove-junction" "id" "junction-a" "reason" "合成删除依据"}] (:reservations first-result))]
    (is (:valid removed))
    (is (thrown? clojure.lang.ExceptionInfo (edit/preview-with-reservations (:candidate removed) [add] (:reservations removed))))
    (is (thrown? clojure.lang.ExceptionInfo (edit/preview-with-reservations base [add] (:reservations removed))))
    (is (not (contains? (edit/preview base [add]) :reservations)))))
