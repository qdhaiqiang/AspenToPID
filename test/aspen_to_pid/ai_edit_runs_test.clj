(ns aspen-to-pid.ai-edit-runs-test
  (:require [aspen-to-pid.ai-edit.audit :as audit]
            [aspen-to-pid.ai-edit.access :as access]
            [aspen-to-pid.evidence :as evidence]
            [clojure.data.json :as json]
            [aspen-to-pid.ai-edit.runs :as runs]
            [aspen-to-pid.ai-edit.gateway :as gateway]
            [aspen-to-pid.ai-edit.tools :as tools]
            [aspen-to-pid.ai-edit.validation :as validation]
            [aspen-to-pid.ai-edit.worker :as worker]
            [aspen-to-pid.edit-plan :as plan]
            [aspen-to-pid.store :as store]
            [clojure.test :refer [deftest is]]))

(def drawing
  {"case" {"units" [{"id" "cooler" "name" "冷却器" "tag" "E-104" "note" "不要泄露"}]
           "streams" [{"id" "outlet" "tag" "S-112" "from" {"unit_id" "cooler" "port_id" "out"} "to" nil}]}
   "pid" {"items" [{"id" "controller" "tag" "TIC-204" "stream_id" "outlet" "kind" "instrument"
                    "symbol_code" "TIC" "status" "confirmed" "reviewer" "reviewer"}]
          "signals" [{"source_id" "controller" "target_id" "valve" "state" "draft"}]}
   "drawing_book" {"active_id" "one" "sheets" [{"id" "one" "snapshot" {}} {"id" "two" "snapshot" {"secret" "private"}}]}})

(deftest tool-boundaries
  (let [run {:snapshot drawing :clauses ["E-104 上增加仪表"] :selection {"id" "cooler"}}
        call #(tools/invoke run #{} %1 {"target" %2})
        obj (call "resolve_target" "E-104")]
    (is (= "cooler" (get-in obj [:data 0 "id"])))
    (is (= obj (call "resolve_target" "")))
    (is (not (re-find #"不要泄露|private" (pr-str obj))))
    (is (= "outlet" (get-in (call "get_neighborhood" "cooler") [:data 0 "id"])))
    (is (= "TIC-204" (get-in (call "list_controls" "cooler") [:data 0 "tag"])))
    (is (false? (:ok (call "read_file" "cooler"))))
    (is (false? (:ok (call "get_neighborhood" "two"))))
    (doseq [entry [{"kind" "write" "target" "cooler"} {"kind" "rename" "target" "two"}
                   {"kind" "rename" "target" "cooler" "patch" []}]]
      (is (false? (:ok (tools/invoke run #{"resolve_target"} "preview_changes" {"actions" [entry]})))))))

(deftest shared-group-invariants
  (let [i {:key 0 :op "instrument"} b {:key 0 :op "bind"}]
    (is (plan/complete? [i b {:key 1 :op "rename"}]))
    (is (not (plan/complete? [b])))
    (is (not (plan/complete? [i])))
    (is (not (plan/complete? [i (assoc b :key 1)])))))

(deftest reject-out-of-scope-diffs
  (let [rows [{:op "rename" :kind "unit" :id "cooler" :after "产品冷却器"}]
        new (assoc-in drawing ["case" "units" 0 "name"] "产品冷却器")]
    (is (= [] (validation/validate! drawing new rows)))
    (doseq [path [["drawing_book" "sheets" 1 "snapshot"] ["case" "streams" 0 "tag"]
                  ["pid" "items" 0 "stream_id"] ["pid" "signals" 0 "state"] ["mapping"]]]
      (is (thrown? clojure.lang.ExceptionInfo (validation/validate! drawing (assoc-in new path "bad") rows))))
    (is (= ["TIC-204"] (validation/validate! drawing
                         (update-in new ["pid" "items" 0] assoc "status" "needs-review" "reviewer" nil) rows)))))

(deftest release-has-one-receipt-and-never-writes-a-version
  (let [id (str (random-uuid)) owner (str (random-uuid))
        run {:run_id id :owner owner :expires_at (+ 50000 (System/currentTimeMillis))
             :marker (atom nil) :state "ready" :preview_digest "proof" :draft_digest "draft" :revision 2}
        body {"draft_digest" "draft" "preview_digest" "proof" "revision" 2 "idempotency_key" (str (random-uuid))}
        request {:remote-addr "127.0.0.1" :headers {"x-edit-owner" owner} :path-params {:run id}}
        cache @#'runs/runs]
    (swap! cache assoc id run)
    (try
      (with-redefs [runs/deployment (constantly "pilot") store/save-version! (fn [& _] (throw (AssertionError.)))]
        (is (= 403 (:status (runs/handle nil "read" (assoc-in request [:headers "x-edit-owner"] (str (random-uuid)))))))
        (is (= 403 (:status (runs/handle nil "read" (assoc request :remote-addr "192.0.2.2")))))
        (is (= 409 (try (#'runs/advance! nil run "apply" (assoc body "revision" 1))
                        (catch Exception e (:status (ex-data e))))))
        (with-redefs [runs/deployment (constantly "shadow")]
          (is (thrown? clojure.lang.ExceptionInfo (#'runs/advance! nil run "apply" body))))
        (let [r (#'runs/advance! nil run "apply" body)]
          (is (= "released" (:state r)))
          (is (string? (:receipt r)))
          (is (= r (#'runs/advance! nil r "apply" body)))
          (is (thrown? clojure.lang.ExceptionInfo (#'runs/advance! nil r "apply" (assoc body "idempotency_key" (str (random-uuid))))))
          (is (thrown? clojure.lang.ExceptionInfo (#'runs/record! run (assoc run :state "ready"))))))
      (finally (swap! cache dissoc id)))))

(deftest head-advance-and-cancellation
  (with-redefs [store/get-version (constantly {:head_version 8})]
    (is (thrown? clojure.lang.ExceptionInfo (#'runs/head! nil {:drawing_id "x" :base_version 7}))))
  (let [marker (atom nil)]
    (worker/cancel! marker)
    (is (= :cancelled @marker))))

(deftest isolated-planner-reads-only-live-snapshot
  (let [r {:snapshot drawing :mode "local" :marker (atom nil) :clauses ["E-104 上增加仪表"]
           :geometry {"edges" [{"id" "stream:outlet" "points" [[0 0] [600 0]]}] "nodes" [] "labels" []}}
        q (first (:questions (worker/plan! r)))
        plan (worker/plan! (assoc r :answers {0 {"tap" "出口另加一个 TI，保留原控制回路"}}))]
    (is (re-find #"S-112.*TIC-204" (:prompt q)))
    (is (= ["instrument" "bind"] (mapv :op (:rows plan))))
    (is (= "outlet" (get-in plan [:rows 1 :stream])))))

(deftest version-evidence-uses-only-issued-receipts
  (let [id (str (random-uuid)) receipt (str (random-uuid))
        after {"case" {"title" "preview"}}
        entry {"event" ":edit-actions/apply" "reason" (str "AI " receipt " · 修改名称")}
        page (assoc after "edit_journal" [entry])
        result #(get-in (audit/attach {} id 1 {} %) [:ai_edit_receipts 0 :fields "case"])]
    (is (nil? (result page)))
    (audit/register! {:snapshot {} :expected_fields (audit/expected {} after)
                      :drawing_id id :base_version 1 :receipt receipt :mode "local"
                      :rows [{:op "rename"}] :expires_at (+ 30000 (System/currentTimeMillis))})
    (is (= "matches_preview" (result page)))
    (is (= "changed_after_preview" (result (assoc page "case" {}))))
    (is (= {} (audit/attach {} "other" 1 {} page)))
    (is (= {} (audit/attach {} id 2 page page)))))

(deftest server-prohibits-retargeting-after-selection
  (with-redefs [worker/plan! (fn [_] {:rows [{:op "symbol" :id "wrong" :key 1}]})]
    (is (thrown? clojure.lang.ExceptionInfo
                 (#'runs/reselect {:rows [{:op "rename" :id "cooler" :key 0}
                                          {:op "symbol" :id "cooler" :key 1}]} [0])))))

(deftest production-denies-online-modes-at-both-boundaries
  (let [req {:remote-addr "192.0.2.2"
             :headers {"host" "workbench" "content-type" "application/json"
                       "origin" "http://workbench" "x-edit-owner" (str (random-uuid))}}]
    (with-redefs [runs/deployment (constantly "isolated") worker/production? (constantly true)]
      (is (runs/available? req))
      (is (not (runs/online? req)))
      (is (not (runs/online? (assoc req :remote-addr "127.0.0.1"))))
      (is (= "/usr/bin/python3" (first (#'worker/command "planner.cjs" "local"))))
      (doseq [mode ["pi" "direct"]]
        (is (thrown? clojure.lang.ExceptionInfo (#'worker/command "worker.mjs" mode)))
        (with-redefs [aspen-to-pid.api/body-json (constantly {"mode" mode})]
          (is (= 403 (:status (runs/handle nil "start" req))))))
      (is (thrown? clojure.lang.ExceptionInfo (#'worker/command "../other" "local"))))
    (with-redefs [runs/deployment (constantly "pilot")]
      (is (not (runs/available? req)))
      (is (runs/online? (assoc req :remote-addr "127.0.0.1"))))))

(deftest model-gateway-is-fixed-and-budgeted
  (let [tools (mapv (fn [name] {"function" {"name" name}})
                    ["resolve_target" "get_neighborhood" "list_controls" "find_symbols" "lookup_rules" "preview_changes"])
        req {"messages" [{"role" "user" "content" "E-104"}] "model" "deepseek-flash"
             "tools" tools "stream" true "url" "untrusted" "max_tokens" 50000}
        clean (gateway/checked-payload req)]
    (with-redefs [gateway/kimi? (constantly true) runs/deployment (constantly "isolated")]
      (is (= "Kimi" (runs/pi-model)))
      (is (= "kimi-for-coding" (get (gateway/checked-payload (assoc req "model" "kimi-for-coding")) "model")))
      (is (thrown? clojure.lang.ExceptionInfo (gateway/checked-payload req))))
    (is (nil? (get clean "url")))
    (is (= 800 (get clean "max_tokens")))
    (doseq [invalid [(assoc req "model" "other") (assoc req "stream" false)
                     (assoc-in req ["tools" 1 "function" "name"] "untrusted")]]
      (is (thrown? clojure.lang.ExceptionInfo (gateway/checked-payload invalid))))
    (doseq [ticket [nil {:id "ticket" :seq 1 :expires 0}
                    {:id "other" :seq 1 :expires Long/MAX_VALUE}
                    {:id "ticket" :seq 7 :expires Long/MAX_VALUE}]]
      (is (thrown? clojure.lang.ExceptionInfo (gateway/relay! ticket {"grant" "ticket" "seq" (:seq ticket) "body" req}))))
    (with-redefs [runs/deployment (constantly "isolated") gateway/configured? (constantly true)]
      (let [request {:remote-addr "127.0.0.1" :headers {"host" "127.0.0.1:3218"}}]
        (is (runs/online? request))
        (is (not (runs/online? (assoc request :remote-addr "192.0.2.2"))))
        (is (not (runs/online? (assoc-in request [:headers "x-forwarded-for"] "192.0.2.2"))))
        (is (not (runs/online? (assoc-in request [:headers "host"] "public:3218"))))))))

(deftest isolated-browser-access
  (with-redefs [access/config (constantly {:host "draw.test" :clients #{"192.0.2.3"}})
                runs/deployment (constantly "isolated") gateway/configured? (constantly true)]
    (let [visit {:remote-addr "192.0.2.4" :headers {"host" "draw.test" "content-type" "application/json"
                                                  "origin" "http://draw.test"}}
          manager (assoc visit :remote-addr "192.0.2.3")
          post (fn [req data] (runs/pair (assoc req :body (java.io.ByteArrayInputStream.
                                                            (.getBytes (json/write-str data) "UTF-8")))))
          reply (post visit {:action "request"})
          member (assoc-in visit [:headers "cookie"] (get-in reply [:headers "Set-Cookie"]))
          approve {:action "approve" :code (get (json/read-str (:body reply)) "code")}]
      (is (= 200 (:status reply)))
      (is (runs/online? manager))
      (is (not (runs/online? member)))
      (is (= 403 (:status (post member approve))))
      (is (= 200 (:status (post manager approve))))
      (is (= 400 (:status (post manager approve))))
      (is (runs/online? member))
      (is (= "member" (runs/access-role member)))
      (doseq [denied [visit (assoc member :remote-addr "192.0.2.9")
                      (assoc-in member [:headers "x-real-ip"] "192.0.2.3")
                      (assoc-in manager [:headers "origin"] "https://wrong.test")
                      (assoc manager :headers {"host" "localhost"})]]
        (is (not (runs/online? denied))))
      (let [client {:remote-addr (str (random-uuid))}]
        (dotimes [_ 20] (access/consume! client))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"本分钟" (access/consume! client)))))))

(deftest branch-proof-is-bound-to-drawing-version-page-and-model
  (let [receipt (str (random-uuid))
        page (fn [name journal] {"drawing_book" {"active_id" "a" "sheets"
                                                  [{"id" "a" "snapshot" {"case" {"name" name}
                                                                          "edit_journal" journal}}]}})
        start (page "old" [])
        result (page "new" [{"event" ":edit-actions/apply" "reason" (str "AI " receipt " · rename")}])
        basis store/branch-geometry-basis
        approved? #(audit/approved-branch? %1 %2 start %3 basis)]
    (is (not (approved? "drawing" 2 result)))
    (audit/register! {:receipt receipt :base_version 2 :drawing_id "drawing" :snapshot start
                      :expected_fields {"case" "digest"} :expires_at (+ 60000 (System/currentTimeMillis))
                      :branch_step (mapv (comp evidence/sha256 basis) [start result])})
    (is (approved? "drawing" 2 result))
    (is (not (approved? "other" 2 result)))
    (is (not (approved? "drawing" 3 result)))
    (is (not (approved? "drawing" 2 (page "new" []))))
    (is (not (approved? "drawing" 2 (assoc-in result ["drawing_book" "sheets" 0 "id"] "b"))))
    (is (not (approved? "drawing" 2 (assoc-in result ["drawing_book" "sheets" 0 "snapshot" "case" "name"] "other"))))))
