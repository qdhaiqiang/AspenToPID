(ns aspen-to-pid.session-test
  (:require [aspen-to-pid.ai-proposal :as ai] [aspen-to-pid.session-store :as sessions]
            [aspen-to-pid.store :as store] [aspen-to-pid.web :as web]
            [clojure.data.json :as json] [clojure.test :refer [deftest is]])
  (:import [java.io ByteArrayInputStream]
           [java.nio.file Files]))

(defn- message [id role text] {:id id :role role :kind "chat" :text text})

(deftest original-input-remains-addressable-after-long-independent-conversations
  (let [path (Files/createTempFile "aspen-chat-test" ".sqlite" (make-array java.nio.file.attribute.FileAttribute 0))
        db (store/open-database! (str path)) a (str (random-uuid)) b (str (random-uuid))
        raw (.getBytes "mock-raster" "UTF-8")
        opening {:id a :role "user" :kind "opening" :text "出图要求\n第二行" :source "json"
                 :files [{:name "图例.png" :media_type "image/png" :purpose "泵图例" :sha256 "mock" :bytes raw}]}
        turns (mapv #(message (str (random-uuid)) "user" (str "修改 " %)) (range 70))]
    (try
      (sessions/save-messages! db a "任务 A" [opening])
      (sessions/save-messages! db b "任务 B" [{:id b :role "user" :kind "opening" :text "另一个任务"}])
      (sessions/save-messages! db a nil turns)
      (sessions/save-messages! db a nil turns)
      (let [history (:messages (sessions/read-session db a))
            file-id (get-in history [0 :files 0 :id])
            context (ai/session-context db a false)]
        (is (= (cons (:text opening) (map :text turns)) (map :text history)))
        (is (= 1 (count (:messages (sessions/read-session db b)))))
        (is (= (seq raw) (seq (:content (sessions/read-file db a file-id)))))
        (is (thrown? clojure.lang.ExceptionInfo (sessions/read-file db b file-id)))
        (is (= "泵图例" (get-in context ["session_materials" 0 :files 0 :purpose])))
        (is (nil? (get context "reference_images")))
        (is (= 1 (count (get (ai/session-context db a true) "reference_images"))))
        (let [captured (atom nil) handler (web/handler db)
              request {:request-method :post :uri (str "/api/sessions/" a "/reference")
                       :headers {"content-type" "application/json"}
                       :body (ByteArrayInputStream. (.getBytes (json/write-str {:text "解读图例" :include_images true}) "UTF-8"))}]
          (with-redefs [ai/configuration (constantly {:host "localhost"})
                        ai/request-model (fn [_ input] (reset! captured input) "{\"answer\":\"见图例.png\"}")]
            (is (= 200 (:status (handler request))))
            (is (= "出图要求\n第二行" (get-in @captured ["session_materials" 0 :text])))
            (is (= 1 (count (get @captured "reference_images"))))))
        (is (thrown? clojure.lang.ExceptionInfo (sessions/save-messages! db a "任务 A" [(assoc opening :text "改写首次输入")]))))
      (finally (Files/deleteIfExists path)))))

(deftest version-freezes-materials-and-library-remains-global
  (let [path (Files/createTempFile "aspen-chat-basis" ".sqlite" (make-array java.nio.file.attribute.FileAttribute 0))
        db (store/open-database! (str path)) a (str (random-uuid)) drawing (str (random-uuid))
        app (web/handler db)
        request (fn [p] (app {:request-method :get :uri p}))]
    (try
      (sessions/save-messages! db a "设计任务" [{:id a :role "user" :kind "opening" :text "要求 A"}])
      ;; Reuse the real saved drawing contract, including its full type mapping.
      (let [book (json/read-str (slurp "fixtures/project/t101-reference-book.json"))
            snapshot (get-in book ["book" "sheets" 0 "snapshot"])]
        (store/create-asset! db "library" "default" "共享图例" (select-keys snapshot ["symbols" "equipment_types" "mapping"]) "初始版本")
        (is (= [a] (mapv :id (sessions/list-sessions db))))
        (is (= 200 (:status (request "/api/assets/library/default"))))
        (store/create-asset! db "drawing" drawing "流程图" snapshot "初始版本" nil nil nil false a)
        (sessions/save-messages! db a nil [{:id (str (random-uuid)) :role "user" :kind "material" :text "新目标"}])
        (store/save-version! db "drawing" drawing 1 snapshot "第二版" nil nil)
        (is (= [drawing] (mapv :id (sessions/drawings (:datasource db) a))))
        (is (= ["要求 A"] (mapv :text (:materials (sessions/version-basis (:datasource db) drawing 1)))))
        (is (= ["要求 A" "新目标"] (mapv :text (:materials (sessions/version-basis (:datasource db) drawing 2)))))
        (is (= 200 (:status (request (str "/api/sessions/" a))))))
      (finally (Files/deleteIfExists path)))))
