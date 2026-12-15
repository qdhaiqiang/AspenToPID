(ns aspen-to-pid.session-api
  (:require [aspen-to-pid.api :as api]
            [aspen-to-pid.session-cases :as cases]
            [aspen-to-pid.session-store :as sessions]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [ring.middleware.multipart-params :as multipart]
            [ring.middleware.multipart-params.byte-array :as memory]
            [ring.util.response :as response])
  (:import [java.io ByteArrayInputStream]
           [java.net URLEncoder]
           [java.security MessageDigest]
           [java.util HexFormat]))

(defn- check [ok message] (when-not ok (sessions/fail! :invalid message)))
(defn- uid [id] (check (and (string? id) (boolean (parse-uuid id))) "会话或消息编号无效。") id)
(defn- sid [request] (get-in request [:path-params :session]))
(defn- limited-text [value size]
  (check (and (string? value) (<= (count value) size)) "文字过长或格式无效。") value)

(defn- image-type [^bytes content]
  (let [prefix (.formatHex (HexFormat/of) content 0 (min 12 (alength content)))]
    (cond (str/starts-with? prefix "89504e470d0a1a0a") "image/png"
          (str/starts-with? prefix "ffd8ff") "image/jpeg"
          (and (str/starts-with? prefix "52494646") (str/ends-with? prefix "57454250")) "image/webp"
          :else (sessions/fail! :invalid "图片请使用 PNG、JPEG 或 WebP 格式。"))))

(defn- file-data [part purpose source?]
  (let [content (:bytes part) name (:filename part)]
    (check (and (bytes? content) (pos? (alength ^bytes content)) (string? name) (<= 1 (count name) 255)) "附件缺少文件名或内容。")
    (when (and source? (> (alength ^bytes content) (* 2 1024 1024))) (sessions/fail! :too-large "Aspen JSON 最大为 2 MB。"))
    {:name name :media_type (if source? "application/json" (image-type content)) :purpose purpose :bytes content
     :sha256 (.formatHex (HexFormat/of) (.digest (MessageDigest/getInstance "SHA-256") ^bytes content))}))

(defn- builtin-file [id]
  (check (cases/label id) "内置案例不存在。")
  (let [name (str id ".json")]
    (with-open [stream (io/input-stream (io/resource (str "public/fixtures/" name)))]
      {:bytes (.readAllBytes stream) :filename name})))

(defn- material [request kind]
  (check (api/same-origin? request) "请从当前工作台上传资料。")
  (let [p (try (multipart/parse-multipart-params request {:encoding "UTF-8" :store (memory/byte-array-store)
                                                           :max-file-size (* 8 1024 1024) :max-file-count 40})
               (catch Exception _ (sessions/fail! :invalid "资料超过上传限制或表单无效。")))
        id (uid (get p "id")) body (str/replace (limited-text (get p "text" "") 16000) "\r\n" "\n")
        source (not-empty (get p "source")) builtin? (and source (str/starts-with? source "builtin/"))
        _ (check (or (nil? source) builtin? (#{"json" "t101"} source)) "无法识别数据来源。")
        source-file (if builtin? (builtin-file (subs source 8)) (get p "simulation"))
        _ (check (= (boolean source) (boolean source-file)) "请选择模拟结果文件。")
        count-images (some-> (get p "images" "0") parse-long)
        _ (check (and count-images (<= 0 count-images 16)) "每条消息最多添加 16 张图片。")
        images (mapv (fn [i] (file-data (get p (str "image" i)) (limited-text (get p (str "use" i) "") 300) false))
                     (range count-images))]
    {:id id :role "user" :kind kind :text body :source source
     :files (cond-> images source-file (conj (file-data source-file "模拟数据" true)))}))

(defn list-all [db _] (api/execute #(api/json-response 200 {:items (sessions/list-sessions db)})))
(defn get-one [db req] (api/execute #(api/json-response 200 (sessions/read-session db (sid req)))))
(defn list-drawings [db req] (api/execute #(api/json-response 200 {:items (sessions/drawings (:datasource db) (sid req))})))

(defn save-material [db opening? request]
  (api/execute
   (fn []
     (let [item (material request (if opening? "opening" "material"))
           session (if opening? (:id item) (sid request))
           title (when opening? (or (some->> (str/split-lines (:text item)) (map str/trim) (remove str/blank?) first (#(when % (subs % 0 (min 52 (count %))))))
                                    (when (str/starts-with? (or (:source item) "") "builtin/") (cases/label (subs (:source item) 8)))
                                    (some-> item :files first :name) "未命名会话"))]
       (sessions/save-messages! db session title [item])
       (api/json-response 201 (sessions/read-session db session))))))

(defn append-chat [db request]
  (api/execute
   (fn []
     (let [items (get (api/body-json request) "messages")]
       (check (and (vector? items) (<= 1 (count items) 100)) "聊天消息无效。")
       (sessions/save-messages! db (sid request) nil
         (mapv (fn [m] (let [role (get m "role")]
                         (check (#{"user" "assistant"} role) "消息角色无效。")
                         {:id (uid (get m "id")) :kind "chat" :role role :text (limited-text (get m "text") 16000)})) items))
       (api/json-response 200 {:saved true})))))

(defn download [db request]
  (api/execute
   (fn []
     (let [file (sessions/read-file db (sid request) (get-in request [:path-params :file]))
           disposition (if (= "application/json" (:media_type file)) "attachment" "inline")]
       (-> (response/response (ByteArrayInputStream. ^bytes (:content file)))
           (response/content-type (:media_type file))
           (response/header "X-Content-Type-Options" "nosniff")
           (response/header "Content-Disposition" (str disposition "; filename*=UTF-8''" (str/replace (URLEncoder/encode (:name file) "UTF-8") "+" "%20"))))))))
