(ns aspen-to-pid.ai-annotation-test
  (:require [aspen-to-pid.ai-annotation :as annotation]
            [aspen-to-pid.ai-bulk :as bulk]
            [aspen-to-pid.ai-proposal :as ai]
            [clojure.data.json :as json]
            [clojure.test :refer [deftest is]]))

(defn- request [payload]
  {:headers {"content-type" "application/json"}
   :body (java.io.ByteArrayInputStream. (.getBytes (json/write-str payload) "UTF-8"))})

(deftest bulk-model-translation-requires-explicit-matching-intent
  (let [input {"text" "请把选中的设备整体向右移动 50 个画布单位。" "selected_ids" ["U1" "U2"]}
        output {"operation" "translate" "direction" "right" "distance" 50}
        calls (atom [])
        invoke (fn [body reply] (with-redefs [ai/configuration (constantly {:model "test"})
                                               ai/request-model (fn [_ context] (swap! calls conj context) reply)]
                                  (bulk/propose (request body))))]
    (let [result (invoke input (json/write-str output))]
      (is (= 200 (:status result)))
      (is (= {"operation" "arrange" "arrangement" "translate-right-50" "ids" ["U1" "U2"]}
             (get (json/read-str (:body result)) "proposal")))
      (is (= input (first @calls))))
    (doseq [bad [(assoc input "text" "不要把选中的设备整体向右移动 50")
                 (assoc input "text" "把选中的设备向右移动")
                 (assoc input "text" "把选中的设备整体向右移动 50 mm")
                 (assoc input "text" "把选中的设备整体向右移动 10001")]]
      (let [before (count @calls)]
        (is (= 422 (:status (invoke bad (json/write-str output)))))
        (is (= before (count @calls)))))
    (doseq [bad [(assoc output "direction" "left") (assoc output "distance" 51)
                 (assoc output "coordinates" []) (dissoc output "distance")]]
      (is (= 422 (:status (invoke input (json/write-str bad))))))))

(deftest bulk-model-must-match-explicit-selected-arrangement
  (let [input {"text" "请把选中的设备左对齐。" "selected_ids" ["U1" "U2"]}
        output {"operation" "arrange" "arrangement" "align-left"}
        calls (atom [])
        invoke (fn [body reply] (with-redefs [ai/configuration (constantly {:model "test"})
                                               ai/request-model (fn [_ context] (swap! calls conj context) reply)]
                                  (bulk/propose (request body))))]
    (let [result (invoke input (json/write-str output))]
      (is (= 200 (:status result)))
      (is (= {"operation" "arrange" "arrangement" "align-left" "ids" ["U1" "U2"]} (get (json/read-str (:body result)) "proposal")))
      (is (= input (first @calls))))
    (doseq [bad [(assoc input "text" "不要把选中的设备左对齐")
                 (assoc input "text" "把选中的设备水平等间距")
                 (assoc input "selected_ids" ["U1" "U1"])
                 (assoc input "selected_ids" ["U1"])
                 (assoc input "case" {})]]
      (let [before (count @calls)]
        (is (= 422 (:status (invoke bad (json/write-str output)))))
        (is (= before (count @calls)))))
    (doseq [[text arrangement] [["把选中的设备顶部对齐" "align-top"]
                                ["把选中的设备水平等间距" "space-horizontal"]
                                ["把选中的设备垂直等间距" "space-vertical"]]]
      (let [body (assoc input "text" text "selected_ids" ["U1" "U2" "U3"])
            reply (assoc output "arrangement" arrangement)]
        (is (= 200 (:status (invoke body (json/write-str reply)))))))
    (doseq [bad [(assoc output "arrangement" "align-top") (assoc output "coordinates" [])]]
      (is (= 422 (:status (invoke input (json/write-str bad))))))))

(deftest annotation-model-classifies-only-an-explicit-selected-operation
  (let [target {"id" "text-1" "kind" "text"}
        input {"text" "请把图面文字 text-1 往右移 50" "annotation" target}
        reply {"operation" "move-text" "kind" "annotation" "id" "text-1"}
        calls (atom [])
        invoke (fn [body output]
                 (with-redefs [ai/configuration (constantly {:model "test"})
                               ai/request-model (fn [_ context] (swap! calls conj context) output)]
                   (annotation/propose (request body))))]
    (let [result (invoke input (json/write-str reply))]
      (is (= 200 (:status result)))
      (is (= {"operation" "move-text" "kind" "annotation" "id" "text-1" "dx" 50.0 "dy" 0}
             (get (json/read-str (:body result)) "proposal")))
      (is (= input (first @calls))))
    (is (= 200 (:status (invoke (assoc input "text" "请把图面文字 text-1 往右挪 50 个画布单位") (json/write-str reply)))))
    (is (= 422 (:status (invoke (assoc input "text" "把图面文字 text-1 往右挪 50 毫米") (json/write-str reply)))))
    (doseq [bad ["不要把图面文字 text-1 向右移动 50" "把图面文字 text-1 向右移动"
                 "把图面文字 text-1 向右移动 0" "把图面文字 text-1 向右移动 10001"
                 "把图面文字 text-10 向右移动 50" "把图面线条 text-1 向右移动 50"]]
      (let [before (count @calls)]
        (is (= 422 (:status (invoke (assoc input "text" bad) (json/write-str reply)))))
        (is (= before (count @calls)))))
    (doseq [bad [(assoc reply "id" "text-2") (assoc reply "operation" "delete") (assoc reply "dx" 50)]]
      (is (= 422 (:status (invoke input (json/write-str bad))))))
    (is (= 422 (:status (invoke input "{\"operation\":\"move-text\",\"operation\":\"delete\",\"kind\":\"annotation\",\"id\":\"text-1\"}"))))
    (is (= 422 (:status (invoke (assoc input "annotation" (assoc target "text" "secret")) (json/write-str reply)))))
    (let [edit (assoc input "text" "请把图面文字 text-1 改为 进料说明")
          result (invoke edit (json/write-str (assoc reply "operation" "edit-text")))]
      (is (= 200 (:status result)))
      (is (= "进料说明" (get-in (json/read-str (:body result)) ["proposal" "after"]))))
    (let [line {"text" "请把图面线条 line-1 往上移 12.5" "annotation" {"id" "line-1" "kind" "polyline"}}
          result (invoke line (json/write-str {"operation" "move-annotation" "kind" "annotation" "id" "line-1"}))]
      (is (= 200 (:status result)))
      (is (= -12.5 (get-in (json/read-str (:body result)) ["proposal" "dy"]))))
    (let [delete (assoc input "text" "请删除图面文字 text-1")]
      (is (= 200 (:status (invoke delete (json/write-str (assoc reply "operation" "delete")))))))))
