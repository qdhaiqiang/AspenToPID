(ns aspen-to-pid.pid-copy-test
  "新图页候选复制及审核历史保护。"
  (:require [clojure.test :refer [deftest is testing]] [clojure.walk :as walk]
            [aspen-to-pid.pid-copy :as copy]
            [aspen-to-pid.store :as store]))

(def source-pid
  {"schema_version" "0.2.0" "source_version" 1
   "items" [{"id" "v1" "kind" "valve" "stream_id" "s1" "function" "阀" "status" "confirmed"
              "reviewer" "工程师" "position" {"x" 1 "y" 2} "pfd_anchor" {"distance" 0.4 "offset" 0}}
             {"id" "i1" "kind" "instrument" "stream_id" "s1" "function" "测点" "status" "proposed"
              "reviewer" nil "position" nil}
             {"id" "r1" "kind" "valve" "stream_id" "s1" "function" "拒绝" "status" "rejected"
              "reviewer" "工程师" "position" nil}]
   "signals" [{"id" "s" "source_id" "i1" "target_id" "v1" "state" "draft"}
              {"id" "old" "source_id" "i1" "target_id" "r1" "state" "withdrawn"}]})

(deftest copy-without-importing-review
  (let [result (copy/candidates-for-new-sheet source-pid 3)]
    (is (= 3 (get result "source_version")))
    (is (= ["v1" "i1"] (mapv #(get % "id") (get result "items"))))
    (is (every? #(and (= "proposed" (get % "status")) (nil? (get % "reviewer")) (nil? (get % "position"))) (get result "items")))
    (is (= {"distance" 0.4 "offset" 0} (get-in result ["items" 0 "pfd_anchor"])))
    (is (= ["s"] (mapv #(get % "id") (get result "signals"))))
    (is (= "confirmed" (get-in source-pid ["items" 0 "status"])))
    (is (nil? (copy/candidates-for-new-sheet source-pid 0)))
    (is (= (walk/keywordize-keys result)
           (copy/candidates-for-new-sheet (walk/keywordize-keys source-pid) 3)))))

(deftest new-page-allows-only-exact-unreviewed-copy
  (let [case-data {"id" "model" "schema_version" "0.2.0"}
        source {"id" "s1" "kind" "pfd" "snapshot" {"case" case-data "pid" source-pid "edit_journal" []}}
        target {"id" "s2" "kind" "pid" "snapshot" {"case" case-data "pid" (copy/candidates-for-new-sheet source-pid 2)}}
        before {"drawing_book" {"sheets" [source]}}
        after {"drawing_book" {"sheets" [source target]}}
        check #'store/drawing-transition-error]
    (is (nil? (check before after 2)))
    (is (string? (check before (assoc-in after ["drawing_book" "sheets" 1 "snapshot" "pid" "items" 0 "status"] "confirmed") 2)))
    (is (string? (check before (assoc-in after ["drawing_book" "sheets" 1 "snapshot" "pid" "items" 0 "function"] "不同阀") 2)))
    (is (string? (check before (assoc-in after ["drawing_book" "sheets" 1 "snapshot" "case" "id"] "other") 2)))))
